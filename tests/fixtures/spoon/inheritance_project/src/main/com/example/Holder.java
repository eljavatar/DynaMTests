package com.example;

/**
 * Fixture de anidamiento (I-SPN-02/I-SPN-03):
 * `Nested` es estatico (no es inner class) e `Inner` no lo es.
 */
public class Holder {

    public static class Nested {

        public void ping() {
        }
    }

    public class Inner {

        public void pong() {
        }
    }
}
