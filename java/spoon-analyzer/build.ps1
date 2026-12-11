# DynaMTests - compilacion reproducible del analizador Spoon (Windows).
# Uso:  powershell -ExecutionPolicy Bypass -File java\spoon-analyzer\build.ps1
# Requisitos: JDK 17+ y Maven 3.9+ en el PATH.

$ErrorActionPreference = "Stop"

# 1) Se resuelven rutas absolutas a partir de la ubicacion del script.
$projectDir = $PSScriptRoot
$repoRoot   = (Resolve-Path (Join-Path $projectDir "..\..")).Path
$toolsDir   = Join-Path $repoRoot "tools\spoon"

# 2) Se valida el entorno antes de compilar (mensajes accionables).
$javaVersion = (& java -version 2>&1 | Out-String)
if ($LASTEXITCODE -ne 0) { throw "No se encontro 'java' en el PATH. Instala JDK 17+." }
Write-Host "JDK detectado:" $javaVersion.Trim()

if (-not (Get-Command mvn -ErrorAction SilentlyContinue)) {
    throw "No se encontro 'mvn' en el PATH. Instala Maven 3.9+."
}

# 3) Compilacion + empaquetado del JAR sombreado.
Push-Location $projectDir
try {
    & mvn -q -DskipTests package
    if ($LASTEXITCODE -ne 0) { throw "mvn package fallo con codigo $LASTEXITCODE" }
} finally {
    Pop-Location
}

# 4) Se localiza el JAR sombreado (shade reemplaza el artefacto principal).
$jar = Get-ChildItem (Join-Path $projectDir "target") -Filter "spoon-analyzer-*.jar" |
       Where-Object { $_.Name -notlike "*sources*" -and $_.Name -notlike "*javadoc*" } |
       Sort-Object LastWriteTime -Descending |
       Select-Object -First 1
if ($null -eq $jar) { throw "No se genero ningun JAR en target/." }

# 5) Se copia al directorio de distribucion con nombre versionado y sufijo -shaded.
New-Item -ItemType Directory -Force -Path $toolsDir | Out-Null
$destination = Join-Path $toolsDir "spoon-analyzer-1.0.0-shaded.jar"
Copy-Item -Force $jar.FullName $destination

# 6) Se publica el checksum para que el wrapper Python pueda verificar integridad.
$hash = (Get-FileHash -Algorithm SHA256 $destination).Hash.ToLowerInvariant()
"$hash  spoon-analyzer-1.0.0-shaded.jar" | Set-Content -Encoding ASCII (Join-Path $toolsDir "spoon-analyzer-1.0.0-shaded.jar.sha256")

Write-Host "JAR generado:" $destination
Write-Host "SHA256:" $hash
