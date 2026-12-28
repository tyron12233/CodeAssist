package dev.ide.lang.jdt.compat;

import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Entry point of a forked command-line VM that runs a tool out of the INSTALLED app, under the class-loader
 * arrangement Android gave the app itself.
 *
 * <p>Why the arrangement matters: at install, {@code dex2oat} verifies the app's dex and records the result
 * beside the APK, together with the class-loader context it holds for (the app's shared libraries, such as
 * {@code PCL[]{PCL[/system_ext/framework/androidx.window.sidecar.jar*3539530913]}}). A VM started as
 * {@code dalvikvm -cp base.apk Main} has a different context, so ART drops that record and verifies every
 * class as it loads. On Android 12 and 12L that is not only slower: the JIT of that release sends interface
 * calls in run-time-verified code to the wrong method, which is what failed every dex merge in a forked D8
 * ({@code IncompatibleClassChangeError: Class '…' does not implement interface 'java.util.Iterator'}).
 *
 * <p>So this class is started from a small dex of its own, rebuilds the loaders the recorded context
 * describes (a {@code PathClassLoader} over the app's APKs, one per shared library, the boot loader as
 * parent, exactly as the framework does) and runs the tool's {@code main} from that. Measured on an Android 12
 * image, with the released app installed and a 10,000-class dex merge: a plain {@code -cp base.apk} fails, the
 * asset fork with the JIT off takes 11 minutes, and this takes 5.5 minutes with the JIT on. A 143-class merge
 * takes 13 s here and 31 s under any other arrangement, the run-time verification being the difference.
 *
 * <p>Nothing tells a VM from the inside whether ART used the record ({@code DexFile.isBackedByOatFile} and
 * {@code getDexOptNeeded} both answer yes on a mismatched context), so the caller keeps another way to run the
 * tool and falls back to it when a run through here fails. A context this class cannot rebuild exits with
 * {@link #EXIT_UNSUPPORTED} before the tool starts.
 *
 * <p>Arguments: the app's dex path ({@code base.apk[:split.apk…]}), the context string recorded in its odex,
 * the tool's main class, then the tool's own arguments. Reflection only and no Android imports, so it compiles
 * in a plain JVM module; a command-line VM applies no hidden-API restrictions.
 */
public final class InstalledAppMain {

    /** Exit status when the recorded context is one this class cannot rebuild; the tool was not started. */
    public static final int EXIT_UNSUPPORTED = 86;

    /** First words of the line printed on that exit, for a caller reading the output. */
    public static final String UNSUPPORTED_PREFIX = "installed-app fork:";

    private InstalledAppMain() {}

    public static void main(String[] args) throws Throwable {
        if (args.length < 3) {
            System.err.println("usage: InstalledAppMain <dex path> <recorded context> <main class> [args…]");
            System.exit(2);
        }
        ClassLoader app;
        try {
            List<Library> libraries = parse(args[1]);
            ClassLoader boot = ClassLoader.getSystemClassLoader().getParent();
            app = loader(args[0], libraries, boot);
        } catch (Throwable t) {
            System.err.println(UNSUPPORTED_PREFIX + " cannot rebuild the app's class loader from '" + args[1] + "': " + t);
            System.exit(EXIT_UNSUPPORTED);
            return;
        }
        Thread.currentThread().setContextClassLoader(app);
        Method main = app.loadClass(args[2]).getMethod("main", String[].class);
        try {
            main.invoke(null, (Object) Arrays.copyOfRange(args, 3, args.length));
        } catch (InvocationTargetException e) {
            throw e.getCause() != null ? e.getCause() : e;
        }
    }

    /** A shared library of a recorded context: its jar(s) and the libraries it depends on in turn. */
    public static final class Library {
        public final String dexPath;
        public final List<Library> libraries;

        Library(String dexPath, List<Library> libraries) {
            this.dexPath = dexPath;
            this.libraries = libraries;
        }
    }

    /**
     * The shared libraries of a recorded context of the one shape an app's own dex is compiled under:
     * {@code PCL[]} (nothing ahead of the app's dex on its own class path), optionally followed by
     * {@code {PCL[lib.jar*checksum]#PCL[other.jar*checksum]{…}}}. Anything else is refused: another loader
     * type, a parent chain ({@code ;}), or entries ahead of the app's dex.
     */
    public static List<Library> parse(String context) {
        Parser p = new Parser(context);
        Library top = p.loader();
        if (p.pos != context.length()) throw new IllegalArgumentException("unexpected '" + context.substring(p.pos) + "'");
        if (!top.dexPath.isEmpty()) throw new IllegalArgumentException("class path ahead of the app's dex: " + top.dexPath);
        return top.libraries;
    }

    private static final class Parser {
        final String s;
        int pos;

        Parser(String s) {
            this.s = s;
        }

        /** {@code PCL[a.jar*1:b.jar*2]} then an optional {@code {loader#loader}}. */
        Library loader() {
            if (!s.startsWith("PCL[", pos)) throw new IllegalArgumentException("not a PathClassLoader at " + pos);
            int close = s.indexOf(']', pos);
            if (close < 0) throw new IllegalArgumentException("unterminated class path");
            StringBuilder path = new StringBuilder();
            String entries = s.substring(pos + 4, close);
            if (!entries.isEmpty()) {
                for (String entry : entries.split(":")) {
                    int star = entry.indexOf('*');   // the checksum ART compares; the loader takes the file
                    if (path.length() > 0) path.append(':');
                    path.append(star < 0 ? entry : entry.substring(0, star));
                }
            }
            pos = close + 1;
            List<Library> libraries = new ArrayList<>();
            if (pos < s.length() && s.charAt(pos) == '{') {
                pos++;
                while (true) {
                    libraries.add(loader());
                    if (pos >= s.length()) throw new IllegalArgumentException("unterminated shared libraries");
                    char c = s.charAt(pos++);
                    if (c == '}') break;
                    if (c != '#') throw new IllegalArgumentException("unexpected '" + c + "' at " + (pos - 1));
                }
            }
            return new Library(path.toString(), libraries);
        }
    }

    /** {@code PathClassLoader(dexPath, null, boot, [loader per library…])}, as the framework builds an app's. */
    private static ClassLoader loader(String dexPath, List<Library> libraries, ClassLoader boot) throws Exception {
        Class<?> pathClassLoader = Class.forName("dalvik.system.PathClassLoader");
        ClassLoader[] shared = new ClassLoader[libraries.size()];
        for (int i = 0; i < shared.length; i++) {
            Library library = libraries.get(i);
            shared[i] = loader(library.dexPath, library.libraries, boot);
        }
        Constructor<?> withShared =
            pathClassLoader.getConstructor(String.class, String.class, ClassLoader.class, ClassLoader[].class);
        return (ClassLoader) withShared.newInstance(dexPath, null, boot, shared.length == 0 ? null : shared);
    }
}
