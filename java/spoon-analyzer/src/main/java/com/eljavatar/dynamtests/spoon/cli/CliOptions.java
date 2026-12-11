package com.eljavatar.dynamtests.spoon.cli;

import com.eljavatar.dynamtests.spoon.AnalyzerException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/**
 * Opciones de linea de comandos, inmutables y validadas.
 *
 * <p>Se parsea a mano (sin dependencias externas) para mantener el JAR pequeno y
 * el contrato explicito. Acepta las dos formas {@code --flag valor} y
 * {@code --flag=valor}; los booleanos aceptan ademas la forma implicita
 * {@code --flag} (equivale a {@code true}).</p>
 */
public final class CliOptions {

    /** Valor por defecto de {@code --max-files}. */
    public static final int DEFAULT_MAX_FILES = 40000;

    /** Valor por defecto de {@code --max-file-size-mb}. */
    public static final int DEFAULT_MAX_FILE_SIZE_MB = 4;

    /** Excludes por defecto cuando el usuario no pasa ninguno. */
    private static final List<String> DEFAULT_EXCLUDES = List.of(
            "**/src/test/**",
            "**/target/**",
            "**/build/**",
            "**/.git/**",
            "**/.gradle/**",
            "**/node_modules/**"
    );

    /** Raiz del repositorio a analizar. */
    private final Path project;
    /** Ruta del JSON de salida. */
    private final Path output;
    /** Modo de compliance: {@code auto}, {@code max} o un entero. */
    private final String compliance;
    /** Si la cascada de niveles esta habilitada. */
    private final boolean complianceCascade;
    /** Encoding solicitado: {@code auto} o un charset explicito. */
    private final String encoding;
    /** Glob de inclusion (vacio = {@code **}/{@code *.java}). */
    private final List<String> includes;
    /** Glob de exclusion (vacio = {@link #DEFAULT_EXCLUDES}). */
    private final List<String> excludes;
    /** Limite de archivos analizados. */
    private final int maxFiles;
    /** Limite de tamano por archivo, en MiB. */
    private final int maxFileSizeMb;
    /** Tamano de bloque para el analisis por partes (0 = deshabilitado). */
    private final int chunkSize;
    /** Classpath opcional para la Tarea 2 (por defecto vacio: no-classpath puro). */
    private final List<String> sourceClasspath;
    /** Si el JSON se escribe con indentacion. */
    private final boolean pretty;

    /** Constructor privado: usar {@link #parse(String[])}. */
    private CliOptions(Builder builder) {
        this.project = builder.project;
        this.output = builder.output;
        this.compliance = builder.compliance;
        this.complianceCascade = builder.complianceCascade;
        this.encoding = builder.encoding;
        this.includes = List.copyOf(builder.includes);
        this.excludes = List.copyOf(builder.excludes);
        this.maxFiles = builder.maxFiles;
        this.maxFileSizeMb = builder.maxFileSizeMb;
        this.chunkSize = builder.chunkSize;
        this.sourceClasspath = List.copyOf(builder.sourceClasspath);
        this.pretty = builder.pretty;
    }

    /**
     * Parsea y valida {@code args}.
     *
     * @param args argumentos del proceso, sin el nombre del programa
     * @return opciones inmutables y validadas
     * @throws AnalyzerException con codigo {@link ExitCodes#USAGE} si algo es invalido
     */
    public static CliOptions parse(String[] args) {
        // 1) Se valida la presencia de argumentos antes de crear el builder.
        if (args == null || args.length == 0) {
            throw new AnalyzerException(ExitCodes.USAGE, "no arguments. Use --help for usage.");
        }

        Builder builder = new Builder();
        // 2) El indice se envuelve en un arreglo para poder avanzarlo desde los helpers.
        int[] index = {0};
        while (index[0] < args.length) {
            // 3) Toda opcion debe empezar por "--"; cualquier otra cosa es un error de uso.
            String raw = args[index[0]];
            if (!raw.startsWith("--")) {
                throw new AnalyzerException(ExitCodes.USAGE, "unexpected token: " + raw);
            }

            // 4) Se separa la clave del valor embebido (forma --clave=valor).
            String key;
            String inline = null;
            int equals = raw.indexOf('=');
            if (equals >= 0) {
                key = raw.substring(2, equals);
                inline = raw.substring(equals + 1);
            } else {
                key = raw.substring(2);
            }

            // 5) Un switch explicito mantiene el contrato legible y auditables los defaults.
            switch (key) {
                case "project" -> builder.project = Paths.get(takeValue(args, index, inline, key));
                case "output" -> builder.output = Paths.get(takeValue(args, index, inline, key));
                case "compliance" -> builder.compliance = takeValue(args, index, inline, key);
                case "compliance-cascade" -> builder.complianceCascade = takeBoolean(args, index, inline);
                case "encoding" -> builder.encoding = takeValue(args, index, inline, key);
                case "include" -> builder.includes.add(takeValue(args, index, inline, key));
                case "exclude" -> builder.excludes.add(takeValue(args, index, inline, key));
                case "max-files" -> builder.maxFiles = takeInt(args, index, inline, key);
                case "max-file-size-mb" -> builder.maxFileSizeMb = takeInt(args, index, inline, key);
                case "chunk-size" -> builder.chunkSize = takeInt(args, index, inline, key);
                case "source-classpath" -> builder.sourceClasspath.add(takeValue(args, index, inline, key));
                case "pretty" -> builder.pretty = takeBoolean(args, index, inline);
                case "help" -> throw new AnalyzerException(ExitCodes.OK, usage());
                default -> throw new AnalyzerException(ExitCodes.USAGE, "unknown option --" + key);
            }
            // 6) Se avanza al siguiente argumento (los helpers ya consumieron el valor si aplica).
            index[0]++;
        }

        // 7) Validaciones de presencia y de rangos.
        if (builder.project == null) {
            throw new AnalyzerException(ExitCodes.USAGE, "--project is required");
        }
        if (builder.output == null) {
            throw new AnalyzerException(ExitCodes.USAGE, "--output is required");
        }
        if (builder.maxFiles <= 0) {
            throw new AnalyzerException(ExitCodes.USAGE, "--max-files must be > 0");
        }
        if (builder.maxFileSizeMb <= 0) {
            throw new AnalyzerException(ExitCodes.USAGE, "--max-file-size-mb must be > 0");
        }
        if (builder.chunkSize < 0) {
            throw new AnalyzerException(ExitCodes.USAGE, "--chunk-size must be >= 0");
        }
        validateCompliance(builder.compliance);
        return new CliOptions(builder);
    }

    /** Verifica que {@code --compliance} sea auto, max o un entero en [1, 25]. */
    private static void validateCompliance(String value) {
        String normalized = value.trim().toLowerCase(Locale.ROOT);
        if (normalized.equals("auto") || normalized.equals("max")) {
            return;
        }
        int level;
        try {
            level = Integer.parseInt(normalized);
        } catch (NumberFormatException ex) {
            throw new AnalyzerException(ExitCodes.USAGE,
                    "--compliance must be 'auto', 'max' or an integer, got: " + value);
        }
        if (level < 1 || level > 25) {
            throw new AnalyzerException(ExitCodes.USAGE, "--compliance out of range [1..25]: " + level);
        }
    }

    /** Devuelve el valor de una opcion, consumiendo el siguiente token si hace falta. */
    private static String takeValue(String[] args, int[] index, String inline, String flag) {
        if (inline != null) {
            return inline;
        }
        if (index[0] + 1 >= args.length) {
            throw new AnalyzerException(ExitCodes.USAGE, "missing value for --" + flag);
        }
        index[0] = index[0] + 1;
        return args[index[0]];
    }

    /** Devuelve el valor entero de una opcion. */
    private static int takeInt(String[] args, int[] index, String inline, String flag) {
        String raw = takeValue(args, index, inline, flag);
        try {
            return Integer.parseInt(raw);
        } catch (NumberFormatException ex) {
            throw new AnalyzerException(ExitCodes.USAGE, "--" + flag + " expects an integer, got: " + raw);
        }
    }

    /**
     * Devuelve el valor booleano de una opcion.
     * Sin valor explicito se asume {@code true}; se consume el siguiente token solo
     * si es {@code true} o {@code false}.
     */
    private static boolean takeBoolean(String[] args, int[] index, String inline) {
        if (inline != null) {
            return Boolean.parseBoolean(inline);
        }
        if (index[0] + 1 < args.length) {
            String next = args[index[0] + 1].toLowerCase(Locale.ROOT);
            if (next.equals("true") || next.equals("false")) {
                index[0] = index[0] + 1;
                return Boolean.parseBoolean(next);
            }
        }
        return true;
    }

    /** Texto de ayuda mostrado por {@code --help}. */
    public static String usage() {
        return String.join(System.lineSeparator(),
                "spoon-analyzer 1.0.0",
                "Usage: java -jar spoon-analyzer.jar --project <dir> --output <file> [options]",
                "  --compliance auto|max|<int>     language level (default: auto)",
                "  --compliance-cascade <bool>     enable detected->max->tolerant ladder (default: true)",
                "  --encoding auto|UTF-8|<charset> source encoding (default: auto)",
                "  --include <glob>                include glob, repeatable",
                "  --exclude <glob>                exclude glob, repeatable",
                "  --max-files <int>               file cap (default: " + DEFAULT_MAX_FILES + ")",
                "  --max-file-size-mb <int>        per-file cap (default: " + DEFAULT_MAX_FILE_SIZE_MB + ")",
                "  --chunk-size <int>              chunked analysis size (default: 0 = disabled)",
                "  --source-classpath <path>       optional classpath entry, repeatable",
                "  --pretty <bool>                 pretty-print JSON (default: false)"
        );
    }

    /** Raiz del repositorio a analizar. */
    public Path project() {
        return project;
    }

    /** Ruta del JSON de salida. */
    public Path output() {
        return output;
    }

    /** Modo de compliance solicitado. */
    public String compliance() {
        return compliance;
    }

    /** Si la cascada de niveles esta habilitada. */
    public boolean complianceCascade() {
        return complianceCascade;
    }

    /** Encoding solicitado. */
    public String encoding() {
        return encoding;
    }

    /** Globs de inclusion. */
    public List<String> includes() {
        return includes;
    }

    /** Globs de exclusion efectivos (los del usuario o los defaults). */
    public List<String> excludes() {
        return excludes.isEmpty() ? DEFAULT_EXCLUDES : Collections.unmodifiableList(excludes);
    }

    /** Limite de archivos. */
    public int maxFiles() {
        return maxFiles;
    }

    /** Limite de tamano por archivo en MiB. */
    public int maxFileSizeMb() {
        return maxFileSizeMb;
    }

    /** Tamano de bloque para analisis por partes. */
    public int chunkSize() {
        return chunkSize;
    }

    /** Classpath opcional (vacio en la Tarea 1). */
    public List<String> sourceClasspath() {
        return sourceClasspath;
    }

    /** Si el JSON se escribe con indentacion. */
    public boolean pretty() {
        return pretty;
    }

    /** Builder mutable usado solo durante el parseo. */
    private static final class Builder {
        private Path project;
        private Path output;
        private String compliance = "auto";
        private boolean complianceCascade = true;
        private String encoding = "auto";
        private final List<String> includes = new ArrayList<>();
        private final List<String> excludes = new ArrayList<>();
        private int maxFiles = DEFAULT_MAX_FILES;
        private int maxFileSizeMb = DEFAULT_MAX_FILE_SIZE_MB;
        private int chunkSize = 0;
        private final List<String> sourceClasspath = new ArrayList<>();
        private boolean pretty = false;
    }
}
