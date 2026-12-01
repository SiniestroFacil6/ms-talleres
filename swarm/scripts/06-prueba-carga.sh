#!/usr/bin/env bash
# Genera carga sobre un endpoint (a traves del API Gateway) para comprobar que el servicio sigue
# respondiendo mientras se escala. Muestra cuantas respuestas llegaron por cada codigo HTTP:
#   200 = atendida por alguna replica | 429 = frenada por el limite de tasa del gateway
#   503 / 000 = servicio no disponible (lo que NO deberia aparecer durante un escalado)
# Uso: bash scripts/06-prueba-carga.sh [url] [peticiones] [concurrencia]
set -euo pipefail

URL="${1:-http://localhost:8000/api/v1/talleres}"
TOTAL="${2:-300}"
CONCURRENCIA="${3:-20}"

echo ">> $TOTAL peticiones a $URL con $CONCURRENCIA en paralelo"
inicio=$(date +%s)
seq "$TOTAL" | xargs -P "$CONCURRENCIA" -I{} curl -s -o /dev/null -w '%{http_code}\n' "$URL" \
  | sort | uniq -c | awk '{print "   HTTP " $2 ": " $1 " respuestas"}'
echo ">> Tiempo total: $(( $(date +%s) - inicio )) s"
