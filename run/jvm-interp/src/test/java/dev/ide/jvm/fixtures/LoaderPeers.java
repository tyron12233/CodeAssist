package dev.ide.jvm.fixtures;

/**
 * A program's own class loader that hands back a class of the program, as the parent of a dex loader does when
 * it is asked for a helper the program ships.
 */
public final class LoaderPeers {
    private LoaderPeers() {}

    /** A class of the program, which the VM interprets: only a stand-in for it exists on the real side. */
    public static final class Helper {}

    public static ClassLoader makeLoader() {
        return new ClassLoader() {
            @Override
            public Class<?> loadClass(String name) {
                return Helper.class;
            }
        };
    }
}
