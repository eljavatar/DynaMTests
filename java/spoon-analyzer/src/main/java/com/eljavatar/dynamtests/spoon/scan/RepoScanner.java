package com.eljavatar.dynamtests.spoon.scan;

import com.eljavatar.dynamtests.spoon.AnalyzerException;
import com.eljavatar.dynamtests.spoon.cli.CliOptions;
import com.eljavatar.dynamtests.spoon.cli.ExitCodes;
import java.io.IOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.regex.Pattern;

/**
 * Descubrimiento determinista de archivos Java en un repositorio.
 *
 * <p>Se usa {@code walkFileTree} (y no {@code Files.walk}) para que un directorio
 * ilegible o un enlace roto no aborte el recorrido: en repositorios corruptos el
 * analisis debe degradarse, no fallar. El orden final se fija ordenando por ruta,
 * lo que hace reproducible el JSON entre ejecuciones y sistemas operativos.</p>
 */
public final class RepoScanner {

    /**
     * Resultado del recorrido.
     *
     * @param files archivos seleccionados, ordenados y normalizados
     * @param skippedTooLarge rutas relativas descartadas por tamano
     * @param truncatedByLimit cuantos archivos se omitieron por {@code --max-files}
     */
    public record ScanResult(List<Path> files, List<String> skippedTooLarge, int truncatedByLimit) {
    }

    /** Opciones efectivas (globs y limites). */
    private final CliOptions options;
    /** Patrones de inclusion compilados. */
    private final List<Pattern> includePatterns;
    /** Patrones de exclusion compilados. */
    private final List<Pattern> excludePatterns;

    /** Construye el scanner compilando los globs una sola vez. */
    public RepoScanner(CliOptions options) {
        this.options = options;
        this.includePatterns = compile(options.includes());
        this.excludePatterns = compile(options.excludes());
    }

    /**
     * Valida y normaliza la raiz del repositorio.
     *
     * @param project valor de {@code --project}
     * @return ruta absoluta normalizada
     * @throws AnalyzerException con {@link ExitCodes#BAD_PROJECT} si no es un directorio
     */
    public static Path requireProjectRoot(Path project) {
        Path normalized = project.toAbsolutePath().normalize();
        if (!Files.isDirectory(normalized)) {
            throw new AnalyzerException(ExitCodes.BAD_PROJECT, "--project is not a directory: " + normalized);
        }
        return normalized;
    }

    /**
     * Recorre el repositorio y devuelve los archivos seleccionados.
     *
     * @param root raiz ya validada por {@link #requireProjectRoot(Path)}
     * @return archivos, descartes por tamano y truncamiento por limite
     */
    public ScanResult scan(Path root) {
        // 1) La lista que captura el visitor debe ser efectivamente final; la copia ordenada se crea despues.
        List<Path> visited = new ArrayList<>();
        List<String> tooLarge = new ArrayList<>();
        long maxBytes = (long) options.maxFileSizeMb() * 1024L * 1024L;

        try {
            Files.walkFileTree(root, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                    // 1) Se poda el subarbol cuando el directorio cae en un exclude
                    //    (por ejemplo target/ o .git/), evitando recorrer miles de archivos.
                    String relative = toPosix(root.relativize(dir).toString());
                    if (!relative.isEmpty() && isExcluded(relative + "/")) {
                        return FileVisitResult.SKIP_SUBTREE;
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                    // 2) Solo interesan fuentes Java seleccionadas por los globs.
                    String relative = toPosix(root.relativize(file).toString());
                    if (!relative.endsWith(".java") || !isIncluded(relative)) {
                        return FileVisitResult.CONTINUE;
                    }
                    // 3) Se descartan archivos gigantes (generados o recursos raros) y se registran.
                    if (attrs.size() > maxBytes) {
                        tooLarge.add(relative);
                        return FileVisitResult.CONTINUE;
                    }
                    visited.add(file.toAbsolutePath().normalize());
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFileFailed(Path file, IOException exc) {
                    // 4) Un archivo ilegible no aborta el repositorio: se ignora y se sigue.
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException ex) {
            throw new AnalyzerException(ExitCodes.IO_ERROR, "cannot scan project tree: " + root, ex);
        }

        // 5) Orden estable: el JSON debe ser identico entre ejecuciones.
        List<Path> collected = new ArrayList<>(visited);
        collected.sort(Comparator.comparing(Path::toString));

        int truncated = 0;
        if (collected.size() > options.maxFiles()) {
            truncated = collected.size() - options.maxFiles();
            collected = new ArrayList<>(collected.subList(0, options.maxFiles()));
        }
        return new ScanResult(List.copyOf(collected), List.copyOf(tooLarge), truncated);
    }

    /** Indica si la ruta relativa (POSIX) cumple algun patron de inclusion. */
    private boolean isIncluded(String relativePath) {
        if (includePatterns.isEmpty()) {
            return true;
        }
        for (Pattern pattern : includePatterns) {
            if (pattern.matcher(relativePath).matches()) {
                return true;
            }
        }
        return false;
    }

    /** Indica si la ruta relativa (POSIX) cae en algun patron de exclusion. */
    private boolean isExcluded(String relativePath) {
        for (Pattern pattern : excludePatterns) {
            if (pattern.matcher(relativePath).matches()) {
                return true;
            }
        }
        return false;
    }

    /** Compila una lista de globs a regex; los globs vacios no generan patron. */
    private static List<Pattern> compile(List<String> globs) {
        List<Pattern> patterns = new ArrayList<>();
        for (String glob : globs) {
            if (glob != null && !glob.isBlank()) {
                patterns.add(globToRegex(glob.trim()));
            }
        }
        return List.copyOf(patterns);
    }

    /**
     * Traduce un glob POSIX a expresion regular.
     * Soporta {@code **} (cualquier numero de segmentos), {@code *} (dentro de un segmento)
     * y {@code ?} (un caracter dentro de un segmento).
     */
    private static Pattern globToRegex(String glob) {
        StringBuilder regex = new StringBuilder("^");
        for (int i = 0; i < glob.length(); i++) {
            char current = glob.charAt(i);
            if (current == '*') {
                boolean doubleStar = i + 1 < glob.length() && glob.charAt(i + 1) == '*';
                if (doubleStar) {
                    i++;
                    // "**/" tambien debe casar cero directorios, para no exigir prefijo.
                    if (i + 1 < glob.length() && glob.charAt(i + 1) == '/') {
                        i++;
                        regex.append("(?:.*/)?");
                    } else {
                        regex.append(".*");
                    }
                } else {
                    regex.append("[^/]*");
                }
            } else if (current == '?') {
                regex.append("[^/]");
            } else if ("\\.[]{}()+-^$|".indexOf(current) >= 0) {
                regex.append('\\').append(current);
            } else {
                regex.append(current);
            }
        }
        regex.append('$');
        return Pattern.compile(regex.toString());
    }

    /** Convierte separadores de plataforma a POSIX para que los globs sean portables. */
    public static String toPosix(String path) {
        return path.replace('\\', '/');
    }
}
