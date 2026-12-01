#!/usr/bin/env bash
# Despliega (o actualiza) el stack completo en el cluster.
# Volver a ejecutarlo con un TAG nuevo hace un rolling update sin caida del servicio.
# Uso: TAG=latest bash scripts/04-desplegar-stack.sh
#      DB_PASSWORD=<clave> bash scripts/04-desplegar-stack.sh   (clave de MySQL; por defecto se genera una)
#      JWT_SECRET=<clave de 32+ caracteres> ...                  (clave compartida ms-usuarios / ms-denuncias)
set -euo pipefail

cd "$(dirname "$0")/.."

# Docker secret con la clave de MySQL (se crea una sola vez; los secrets son inmutables)
SECRET=siniestrofacil_db_password
if docker secret inspect "$SECRET" >/dev/null 2>&1; then
  echo ">> El secret $SECRET ya existe (se reutiliza)"
else
  CLAVE="${DB_PASSWORD:-$(head -c 24 /dev/urandom | od -An -tx1 | tr -d ' \n')}"
  printf '%s' "$CLAVE" | docker secret create "$SECRET" - >/dev/null
  echo ">> Secret $SECRET creado"
  if docker volume ls -q | grep -q '^siniestrofacil_datos-'; then
    echo "!! Ya existen volumenes de MySQL de un despliegue anterior: MySQL conserva la clave con la que"
    echo "!! se inicializaron. Si no coincide con el secret, elimina el stack y los volumenes:"
    echo "!!   bash scripts/08-eliminar-stack.sh && docker volume rm \$(docker volume ls -q | grep '^siniestrofacil_datos-')"
  fi
fi

docker stack deploy --with-registry-auth -c docker-stack.yml siniestrofacil
sleep 5
docker stack services siniestrofacil
echo
echo ">> API Gateway (unico punto de entrada): http://localhost:8000"
echo "     /api/v2/talleres  /api/v2/asignaciones  /api/v2/denuncias  /api/v1/usuarios  /api/v2/polizas"
echo ">> Visualizador del cluster: http://localhost:8080"
