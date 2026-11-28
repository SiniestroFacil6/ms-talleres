#!/usr/bin/env bash
# Inicializa el cluster Docker Swarm en ESTE equipo, que queda como nodo manager (lider).
# Uso: bash scripts/01-iniciar-swarm.sh [IP_DEL_MANAGER]
#   La IP es la que usaran los otros nodos para unirse (en Play with Docker: la IP del nodo).
set -euo pipefail

if [ "$(docker info --format '{{.Swarm.LocalNodeState}}')" = "active" ]; then
  echo ">> Este nodo ya pertenece a un Swarm."
else
  if [ -n "${1:-}" ]; then
    docker swarm init --advertise-addr "$1"
  else
    docker swarm init
  fi
fi

echo
echo "================ Comandos para unir nodos ================"
echo ">> Para agregar un WORKER, ejecutar en el otro nodo:"
docker swarm join-token worker | grep "docker swarm join"
echo
echo ">> Para agregar otro MANAGER (usar 3 o 5 managers en produccion):"
docker swarm join-token manager | grep "docker swarm join"
echo "=========================================================="
docker node ls
