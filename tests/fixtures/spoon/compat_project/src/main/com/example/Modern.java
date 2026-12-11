package com.example;

/**
 * Fixture de cascada de compliance (I-SPN-06).
 * `record` requiere Java 16+, por lo que el intento con nivel 8 (declarado en el
 * pom del fixture) falla y el analizador debe reintentar con el nivel maximo.
 */
public class Modern {

    public record Point(int x, int y) {
    }

    public String describe() {
        var point = new Point(1, 2);
        return point.toString();
    }
}
