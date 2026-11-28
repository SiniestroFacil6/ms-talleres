#!/usr/bin/env bash
# Ajusta el numero de replicas de un microservicio (escalado horizontal).
# Uso: bash scripts/05-escalar.sh <servicio> <replicas>
#   ej: bash scripts/05-escalar.sh ms-talleres 6     (escalar hacia arriba)
#       bash scripts/05-escalar.sh ms-talleres 2     (escalar hacia abajo)
set -euo pipefail

SERVICIO="${1:?Indica el servicio: ms-usuarios | ms-denuncias | ms-talleres | ms-polizas | api-gateway}"
REPLICAS="${2:?Indica el numero de replicas}"

docker service scale "siniestrofacil_${SERVICIO}=${REPLICAS}"
docker service ps "siniestrofacil_${SERVICIO}" --filter desired-state=running \
  --format 'table {{.Name}}\t{{.Node}}\t{{.CurrentState}}'
