#!/usr/bin/env bash
# Construye las imagenes de los 4 microservicios desde sus repositorios y las publica
# en el registro del cluster.
# Requiere los repositorios clonados uno al lado del otro:
#   <carpeta>/ms-denuncias  <carpeta>/ms-usuarios  <carpeta>/ms-polizas  <carpeta>/ms-talleres
# Uso: bash scripts/03-construir-y-publicar.sh [tag]     (por defecto: latest)
set -euo pipefail

TAG="${1:-latest}"
REGISTRY="${REGISTRY:-127.0.0.1:5000}"
RAIZ="$(cd "$(dirname "$0")/../../.." && pwd)"

for servicio in ms-usuarios ms-denuncias ms-talleres ms-polizas; do
  ruta="$RAIZ/$servicio"
  if [ ! -f "$ruta/Dockerfile" ]; then
    echo "!! No se encontro $ruta/Dockerfile (clona el repositorio $servicio junto a ms-talleres)"
    exit 1
  fi
  imagen="$REGISTRY/$servicio:$TAG"
  echo ">> Construyendo $imagen"
  docker build -t "$imagen" "$ruta"
  echo ">> Publicando $imagen"
  docker push "$imagen"
done
echo ">> Imagenes publicadas:"
curl -s "http://$REGISTRY/v2/_catalog"; echo
