#!/usr/bin/env bash
# Crea un registro de imagenes privado dentro del cluster (servicio "registry").
# Gracias al routing mesh, todos los nodos lo ven en 127.0.0.1:5000, asi los workers
# pueden descargar las imagenes que se construyen en el manager.
set -euo pipefail

if docker service inspect registry >/dev/null 2>&1; then
  echo ">> El registro ya existe"
else
  docker service create --name registry --publish published=5000,target=5000 \
    --constraint node.role==manager registry:2
fi
echo ">> Esperando a que el registro responda..."
for _ in $(seq 1 30); do
  if curl -fs http://127.0.0.1:5000/v2/ >/dev/null; then echo ">> Registro listo en 127.0.0.1:5000"; exit 0; fi
  sleep 2
done
echo "!! El registro no respondio. Revisar: docker service ps registry"
exit 1
