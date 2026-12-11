package com.eljavatar.dynamtests.spoon.compliance;

import com.eljavatar.dynamtests.spoon.cli.CliOptions;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Deteccion del nivel de lenguaje ({@code complianceLevel}) de un repositorio.
 *
 * <p>Se leen los descriptores de build mas comunes y se toma el <b>maximo</b> de
 * los niveles declarados: un nivel mayor puede parsear codigo de nivel menor, de
 * modo que el maximo es siempre la opcion segura cuando un repositorio es
 * multimodulo o mezcla modulos con niveles distintos.</p>
 *
 * <p>Si no hay evidencia, se devuelve {@link ComplianceDecision#none(String)} y el
 * planner usara su maximo preferido. Nunca se lanza una excepcion por un build
 * file ilegible: el peor caso es caer al fallback.</p>
 */
public final class ComplianceLevelDetector {

    /** Limite superior documentado por Spoon 11.5.x (Java 25). */
    public static final int HARD_MAX = 25;

    /** Profundidad maxima para buscar descriptores en repositorios multimodulo. */
    private static final int MAX_SEARCH_DEPTH = 3;

    /** Propiedades de Maven que declaran el nivel de compilacion. */
    private static final Pattern POM_PATTERN = Pattern.compile(
            "<(?:maven\\.compiler\\.(?:release|source|target)|java\\.version)>\\s*([0-9][0-9._]*)\\s*<");

    /** Propiedades de Gradle que declaran el nivel de compilacion. */
    private static final List<Pattern> GRADLE_PATTERNS = List.of(
            Pattern.compile("sourceCompatibility\\s*=\\s*(?:JavaVersion\\.VERSION_)?['\"]?([0-9][0-9._]*)"),
            Pattern.compile("targetCompatibility\\s*=\\s*(?:JavaVersion\\.VERSION_)?['\"]?([0-9][0-9._]*)"),
            Pattern.compile("JavaLanguageVersion\\.of\\(\\s*([0-9]+)\\s*\\)")
    );

    /** Preferencias del compilador de Eclipse (.settings/org.eclipse.jdt.core.prefs). */
    private static final Pattern JDT_PREFS_PATTERN = Pattern.compile(
            "org\\.eclipse\\.jdt\\.core\\.compiler\\.(?:compliance|source|codegen\\.targetPlatform)\\s*=\\s*([0-9][0-9._]*)");

    /** Execution environment declarado en .classpath. */
    private static final Pattern CLASSPATH_PATTERN = Pattern.compile("(?:JavaSE-|execEnv/)([0-9][0-9._]*)");

    /** Constructor privado: la clase es un contenedor de utilidades. */
    private ComplianceLevelDetector() {
    }

    /**
     * Resuelve el nivel a intentar primero.
     *
     * @param root raiz del repositorio
     * @param options opciones (para honrar {@code --compliance})
     * @return decision con nivel, origen y evidencia
     */
    public static ComplianceDecision detect(Path root, CliOptions options) {
        // 1) Un valor explicito en CLI gana siempre: reproducibilidad de experimentos.
        String requested = options.compliance() == null ? "auto" : options.compliance().trim().toLowerCase(Locale.ROOT);
        if (requested.equals("max")) {
            return ComplianceDecision.max();
        }
        if (!requested.equals("auto")) {
            try {
                return ComplianceDecision.fromCli(clamp(Integer.parseInt(requested)));
            } catch (NumberFormatException ex) {
                // 2) Si el valor es invalido se cae al modo automatico en lugar de abortar.
                return detectFromProject(root);
            }
        }
        return detectFromProject(root);
    }

    /** Recorre los descriptores del proyecto y devuelve el nivel maximo encontrado. */
    private static ComplianceDecision detectFromProject(Path root) {
        List<ComplianceDecision> found = new ArrayList<>();

        // 3) Descriptores en la raiz y en submodulos hasta MAX_SEARCH_DEPTH.
        for (Path candidate : findDescriptors(root)) {
            String relative = root.relativize(candidate).toString().replace('\\', '/');
            String fileName = candidate.getFileName().toString();
            List<ComplianceDecision> decisions;
            if (fileName.equals("pom.xml")) {
                decisions = scanFile(candidate, POM_PATTERN, relative, "pom.xml", false);
            } else if (fileName.equals("build.gradle") || fileName.equals("build.gradle.kts")) {
                decisions = scanGradle(candidate, relative);
            } else if (fileName.equals("org.eclipse.jdt.core.prefs")) {
                decisions = scanFile(candidate, JDT_PREFS_PATTERN, relative, "jdt-prefs", false);
            } else if (fileName.equals(".classpath")) {
                decisions = scanFile(candidate, CLASSPATH_PATTERN, relative, ".classpath", true);
            } else {
                decisions = List.of();
            }
            found.addAll(decisions);
        }

        // 4) Sin evidencia: el planner decidira el maximo.
        if (found.isEmpty()) {
            return ComplianceDecision.none("no build descriptor with a java level was found");
        }

        // 5) Se elige el nivel mas alto (puede parsear todo lo de niveles menores).
        ComplianceDecision best = found.get(0);
        for (ComplianceDecision decision : found) {
            if (decision.level() > best.level()) {
                best = decision;
            }
        }
        return best;
    }

    /** Lista los descriptores conocidos sin salir del repositorio. */
    private static List<Path> findDescriptors(Path root) {
        List<Path> descriptors = new ArrayList<>();
        // 1) Archivos en la raiz (los mas habituales en repositorios de un solo modulo).
        descriptors.add(root.resolve("pom.xml"));
        descriptors.add(root.resolve("build.gradle"));
        descriptors.add(root.resolve("build.gradle.kts"));
        descriptors.add(root.resolve(".settings").resolve("org.eclipse.jdt.core.prefs"));
        descriptors.add(root.resolve(".classpath"));

        // 2) Submodulos: se recorren hasta MAX_SEARCH_DEPTH niveles buscando build files.
        try (Stream<Path> stream = Files.walk(root, MAX_SEARCH_DEPTH)) {
            stream.filter(Files::isRegularFile)
                    .filter(path -> {
                        String name = path.getFileName().toString();
                        return name.equals("pom.xml") || name.equals("build.gradle") || name.equals("build.gradle.kts");
                    })
                    .filter(path -> !path.startsWith(root.resolve("target")))
                    .filter(path -> !path.startsWith(root.resolve("build")))
                    .forEach(descriptors::add);
        } catch (IOException | RuntimeException ex) {
            // 3) Un arbol ilegible solo reduce la evidencia: se conservan los descriptores de la raiz.
            return descriptors;
        }
        return descriptors;
    }

    /** Aplica un patron a un archivo y devuelve todas las coincidencias normalizadas. */
    private static List<ComplianceDecision> scanFile(Path file, Pattern pattern, String relative,
                                                     String sourceKind, boolean javaSePrefix) {
        Optional<String> content = readQuietly(file);
        if (content.isEmpty()) {
            return List.of();
        }
        List<ComplianceDecision> decisions = new ArrayList<>();
        Matcher matcher = pattern.matcher(content.get());
        while (matcher.find()) {
            int level = normalizeLevel(matcher.group(1));
            if (level > 0) {
                String evidence = relative + ": " + matcher.group(0).trim();
                decisions.add(new ComplianceDecision(level, sourceKind + ":" + relative, evidence));
            }
        }
        return decisions;
    }

    /** Aplica los tres patrones de Gradle a un archivo. */
    private static List<ComplianceDecision> scanGradle(Path file, String relative) {
        Optional<String> content = readQuietly(file);
        if (content.isEmpty()) {
            return List.of();
        }
        List<ComplianceDecision> decisions = new ArrayList<>();
        for (Pattern pattern : GRADLE_PATTERNS) {
            Matcher matcher = pattern.matcher(content.get());
            while (matcher.find()) {
                int level = normalizeLevel(matcher.group(1));
                if (level > 0) {
                    String evidence = relative + ": " + matcher.group(0).trim();
                    decisions.add(new ComplianceDecision(level, "gradle:" + relative, evidence));
                }
            }
        }
        return decisions;
    }

    /** Lee un archivo como latin-1 (nunca falla) y devuelve vacio si no existe. */
    private static Optional<String> readQuietly(Path file) {
        try {
            if (!Files.isRegularFile(file)) {
                return Optional.empty();
            }
            return Optional.of(new String(Files.readAllBytes(file), StandardCharsets.ISO_8859_1));
        } catch (IOException | RuntimeException ex) {
            return Optional.empty();
        }
    }

    /**
     * Normaliza un token de version a un nivel entero.
     * Soporta las formas {@code 1.8}, {@code 8}, {@code 11}, {@code 17}, {@code 21}, {@code 25}.
     */
    static int normalizeLevel(String raw) {
        if (raw == null) {
            return -1;
        }
        String token = raw.trim().replace('_', '.').replace(" ", "");
        if (token.isEmpty()) {
            return -1;
        }
        // 1) Forma historica "1.N": el nivel es N (1.8 -> 8, 1.7 -> 7).
        if (token.startsWith("1.")) {
            token = token.substring(2);
        }
        // 2) Se corta en el primer punto restante ("11.0.2" -> "11").
        int dot = token.indexOf('.');
        if (dot > 0) {
            token = token.substring(0, dot);
        }
        try {
            return clamp(Integer.parseInt(token));
        } catch (NumberFormatException ex) {
            return -1;
        }
    }

    /** Restringe el nivel al rango admitido por Spoon. */
    private static int clamp(int level) {
        if (level < 1) {
            return 1;
        }
        return Math.min(level, HARD_MAX);
    }
}
