#!/usr/bin/env bash
# DynaMTests - compilacion reproducible del analizador Spoon (POSIX).
# Uso:  bash java/spoon-analyzer/build.sh
# Requisitos: JDK 17+ y Maven 3.9+ en el PATH.
set -euo pipefail

# 1) Rutas absolutas derivadas de la ubicacion del script.
PROJECT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "${PROJECT_DIR}/../.." && pwd)"
TOOLS_DIR="${REPO_ROOT}/tools/spoon"

# 2) Validacion del toolchain.
command -v java >/dev/null 2>&1 || { echo "ERROR: 'java' no esta en el PATH (requiere JDK 17+)." >&2; exit 1; }
command -v mvn  >/dev/null 2>&1 || { echo "ERROR: 'mvn' no esta en el PATH (requiere Maven 3.9+)." >&2; exit 1; }
echo "JDK: $(java -version 2>&1 | head -n 1)"

# 3) Compilacion y empaquetado.
cd "${PROJECT_DIR}"
mvn -q -DskipTests package

# 4) Localizacion del JAR sombreado.
JAR_PATH="$(ls -t "${PROJECT_DIR}"/target/spoon-analyzer-*.jar | head -n 1)"
[ -f "${JAR_PATH}" ] || { echo "ERROR: no se genero ningun JAR en target/." >&2; exit 1; }

# 5) Copia al directorio de distribucion.
mkdir -p "${TOOLS_DIR}"
DEST="${TOOLS_DIR}/spoon-analyzer-1.0.0-shaded.jar"
cp -f "${JAR_PATH}" "${DEST}"

# 6) Checksum SHA256 para verificacion desde Python.
( cd "${TOOLS_DIR}" && sha256sum "spoon-analyzer-1.0.0-shaded.jar" > "spoon-analyzer-1.0.0-shaded.jar.sha256" )

echo "JAR generado: ${DEST}"
cat "${DEST}.sha256"
