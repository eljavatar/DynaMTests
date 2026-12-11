package com.eljavatar.dynamtests.spoon.collect;

import com.eljavatar.dynamtests.spoon.model.AnalysisDocument.FileEntry;
import com.eljavatar.dynamtests.spoon.model.AnalysisDocument.TypeEntry;
import com.eljavatar.dynamtests.spoon.model.AnalysisDocument.TypeRef;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * Indice de herencia del proyecto (punto (a) del encargo).
 *
 * <p>Construye las relaciones hacia arriba ({@code superclass}, {@code interfaces})
 * y hacia abajo ({@code subtypes_in_project}), estas ultimas imposibles de
 * obtener con un analisis por archivo aislado. El indice global
 * {@code subtypes_by_supertype} permite al consumidor responder "quien hereda de
 * X" sin recorrer todo el documento.</p>
 *
 * <p>Solo se consideran relaciones internas del proyecto: los supertipos ausentes
 * del repositorio (por ejemplo {@code java.lang.Object} o librerias externas) se
 * descartan del indice para no agregar ruido.</p>
 */
public final class InheritanceIndexer {

    /** Constructor privado: la clase es un contenedor de utilidades. */
    private InheritanceIndexer() {
    }

    /**
     * Enlaza herencia y subtipos sobre todos los tipos del analisis.
     *
     * @param files archivos ya construidos por {@code TypeCollector}
     * @return mapa con {@code types_by_qualified_name} y {@code subtypes_by_supertype}
     */
    public static Map<String, Object> link(List<FileEntry> files) {
        // 1) Indice de tipos por nombre calificado (ordenado para determinismo).
        Map<String, TypeEntry> byQualified = new TreeMap<>();
        Map<String, List<String>> bySimpleName = new TreeMap<>();
        for (FileEntry file : files) {
            for (TypeEntry type : file.types) {
                byQualified.put(type.qualifiedName, type);
                bySimpleName.computeIfAbsent(type.simpleName, key -> new ArrayList<>()).add(type.qualifiedName);
            }
        }

        // 2) Aristas hijo -> padre; se resuelven por nombre calificado o, si Spoon
        //    no pudo calificar (noClasspath), por nombre simple cuando es inequivoco.
        Map<String, Set<String>> childrenByParent = new TreeMap<>();
        for (TypeEntry type : byQualified.values()) {
            List<String> parents = new ArrayList<>();
            if (type.superclass != null) {
                addParent(parents, type.superclass, byQualified, bySimpleName);
            }
            for (TypeRef interfaceReference : type.interfaces) {
                addParent(parents, interfaceReference, byQualified, bySimpleName);
            }
            for (String parent : parents) {
                childrenByParent.computeIfAbsent(parent, key -> new TreeSet<>()).add(type.qualifiedName);
                if (!type.supertypesInProject.contains(parent)) {
                    type.supertypesInProject.add(parent);
                }
            }
            Collections.sort(type.supertypesInProject);
        }

        // 3) Aristas padre -> hijos, en orden alfabetico.
        for (TypeEntry type : byQualified.values()) {
            Set<String> children = childrenByParent.getOrDefault(type.qualifiedName, Set.of());
            type.subtypesInProject.addAll(children);
        }

        // 4) Bloque de indices para el JSON.
        Map<String, Object> typesIndex = new TreeMap<>();
        for (TypeEntry type : byQualified.values()) {
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("file", type.file);
            entry.put("type_order", type.declarationOrder);
            typesIndex.put(type.qualifiedName, entry);
        }
        Map<String, Object> subtypesIndex = new TreeMap<>();
        for (Map.Entry<String, Set<String>> entry : childrenByParent.entrySet()) {
            subtypesIndex.put(entry.getKey(), List.copyOf(entry.getValue()));
        }

        Map<String, Object> index = new LinkedHashMap<>();
        index.put("types_by_qualified_name", typesIndex);
        index.put("subtypes_by_supertype", subtypesIndex);
        return index;
    }

    /**
     * Resuelve el nombre de un supertipo contra los tipos del proyecto.
     *
     * @param parents acumulador de nombres calificados resueltos
     * @param reference supertipo tal como lo reporta Spoon
     * @param byQualified tipos del proyecto por nombre calificado
     * @param bySimpleName tipos del proyecto por nombre simple
     */
    private static void addParent(List<String> parents, TypeRef reference,
                                  Map<String, TypeEntry> byQualified, Map<String, List<String>> bySimpleName) {
        String qualified = reference.qualifiedName();
        // 1) Coincidencia directa por nombre calificado.
        if (qualified != null && byQualified.containsKey(qualified)) {
            parents.add(qualified);
            return;
        }
        // 2) Coincidencia por nombre simple solo si es inequivoca dentro del proyecto.
        List<String> candidates = bySimpleName.getOrDefault(reference.simpleName(), List.of());
        if (candidates.size() == 1) {
            parents.add(candidates.get(0));
        }
    }
}
