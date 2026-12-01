#!/usr/bin/env bash
# Muestra el estado del cluster: nodos, servicios y en que nodo corre cada replica.
set -euo pipefail

echo "================ Nodos ================"
docker node ls
echo
echo "================ Servicios ================"
docker stack services siniestrofacil
echo
echo "================ Replicas por nodo ================"
docker stack ps siniestrofacil --filter desired-state=running \
  --format 'table {{.Name}}\t{{.Node}}\t{{.CurrentState}}'
echo
echo "================ Salud de los contenedores en este nodo ================"
docker ps --filter label=com.docker.stack.namespace=siniestrofacil \
  --format 'table {{.Names}}\t{{.Status}}'
echo
echo "================ API Gateway ================"
curl -s -o /dev/null -w 'GET /api/v2/talleres via gateway -> HTTP %{http_code}\n' \
  http://localhost:8000/api/v2/talleres || echo "El gateway no responde en el puerto 8000"
