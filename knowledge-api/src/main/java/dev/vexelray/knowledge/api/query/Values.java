package dev.vexelray.knowledge.api.query;

import java.util.Arrays;
import java.util.List;
import java.util.Objects;

/** Equality of column values as data: {@code byte[]} by content, arrays element by element, the rest by equals. */
final class Values {

    private Values() {
    }

    static boolean same(Object a, Object b) {
        if (a instanceof byte[] x && b instanceof byte[] y) {
            return Arrays.equals(x, y);
        }
        if (a instanceof List<?> x && b instanceof List<?> y) {
            if (x.size() != y.size()) {
                return false;
            }
            for (int i = 0; i < x.size(); i++) {
                if (!same(x.get(i), y.get(i))) {
                    return false;
                }
            }
            return true;
        }
        return Objects.equals(a, b);
    }

    static int hash(Object v) {
        if (v instanceof byte[] b) {
            return Arrays.hashCode(b);
        }
        if (v instanceof List<?> l) {
            int h = 1;
            for (Object e : l) {
                h = 31 * h + hash(e);
            }
            return h;
        }
        return Objects.hashCode(v);
    }
}
