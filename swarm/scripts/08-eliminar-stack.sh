#!/usr/bin/env bash
# Elimina el stack (los volumenes con los datos de MySQL y el secret se conservan).
# Para borrar tambien los datos:  docker volume rm $(docker volume ls -q | grep '^siniestrofacil_datos-')
# Para borrar el secret:          docker secret rm siniestrofacil_db_password
# Para salir del cluster:         docker swarm leave --force
set -euo pipefail
docker stack rm siniestrofacil
