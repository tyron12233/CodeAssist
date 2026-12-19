package dev.ide.debug.jdwp.fixtures;

/** The program the client tests debug. Tests find lines by the markers in the comments, not by number. */
public class DebugTarget {
    static int calls = 0;

    public static void main(String[] args) {
        Point origin = new Point(3, 4);
        String label = "origin";
        int[] squares = new int[3];
        for (int i = 0; i < squares.length; i++) {
            squares[i] = square(i + 1);
        }
        report(origin, label, squares);
    }

    static int square(int x) {
        calls++; // LINE:square-entry
        int r = x * x; // LINE:square-body
        return r; // LINE:square-return
    }

    static void report(Point p, String label, int[] values) {
        int sum = values[0] + values[1] + values[2]; // LINE:report-entry
        System.out.println(label + " " + p.x + "," + p.y + " sum=" + sum);
    }

    static class Point {
        final int x;
        final int y;

        Point(int x, int y) {
            this.x = x;
            this.y = y;
        }
    }
}
