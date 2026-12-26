package dev.trongphu.verifier.adapter;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;

/** Calls a chain of no-argument getters such as "getCheck.getName". */
final class Reflect {
    private Reflect() {}

    static Object path(Object root, String path) {
        Object value = root;
        if (path == null || path.isBlank()) return null;
        for (String name : path.split("\\.")) {
            if (value == null) return null;
            try {
                Method method = value.getClass().getMethod(name);
                method.trySetAccessible();
                value = method.invoke(value);
            } catch (NoSuchMethodException | IllegalAccessException | InvocationTargetException e) {
                return null;
            }
        }
        return value;
    }

    static double number(Object value) { return value instanceof Number n ? n.doubleValue() : -1; }

    static String text(Object value) { return value == null ? "" : String.valueOf(value); }
}
