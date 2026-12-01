# SiniestroFácil en Docker Swarm

Esta carpeta tiene lo necesario para levantar el sistema completo en contenedores: cuatro microservicios, cuatro bases de datos MySQL y un API Gateway (nginx). Se puede usar de dos formas:

| Archivo | Para qué sirve |
|---|---|
| `docker-compose.yml` | Entorno **local** con Docker Compose: construye las imágenes desde el código y levanta todo en un solo equipo. |
| `docker-stack.yml` | Despliegue **distribuido** en un clúster Docker Swarm: réplicas, healthchecks, rolling update, límites de recursos, Docker secrets, red overlay y API Gateway como único punto de entrada. |
| `gateway/nginx.conf` | Configuración del API Gateway: rutas por microservicio, límite de tasa y rutas internas ocultas. |
| `scripts/` | Scripts para iniciar el clúster, publicar imágenes, desplegar, escalar, generar carga y ver el estado. |

```
                        ┌──────────────────── red overlay "backend" ─────────────────────┐
 Cliente ──:8000──► api-gateway (nginx) ──►  ms-usuarios  (x2) ──► mysql-usuarios
                    · rutas /api/v2/...  ──►  ms-denuncias (x2) ──► mysql-denuncias
                    · 429 si excede tasa ──►  ms-talleres  (x3) ──► mysql-talleres
                    · oculta /actuator   ──►  ms-polizas   (x2) ──► mysql-polizas
                        └────────────────────────────────────────────────────────────────┘
```

## Requisitos

- Docker Desktop (o Docker Engine 24+) con Docker Compose v2.
- Los cuatro repositorios clonados **uno al lado del otro**:

```
mi-carpeta/
├── ms-denuncias/
├── ms-usuarios/
├── ms-polizas/
└── ms-talleres/      ← esta carpeta swarm/ está aquí
```

```bash
git clone https://github.com/SiniestroFacil6/ms-denuncias.git
git clone https://github.com/SiniestroFacil6/ms-usuarios.git
git clone https://github.com/SiniestroFacil6/ms-polizas.git
git clone https://github.com/SiniestroFacil6/ms-talleres.git
```

> `ms-usuarios` es un repositorio **privado** de la organización: para clonarlo se necesita acceso a SiniestroFacil6 (si `git clone` pide credenciales o responde *Repository not found*, solicitar acceso al equipo). Su rama por defecto es `develop`.

- En Windows, los scripts `.sh` se ejecutan desde **Git Bash**, que viene incluido con Git for Windows.

---

## 1. Entorno local con Docker Compose

```bash
cd ms-talleres/swarm
docker compose up --build -d      # construye las 4 imágenes y levanta 9 contenedores
docker compose ps                 # estado y salud (healthy) de cada contenedor
docker compose logs -f ms-talleres
```

| Microservicio | Directo | A través del API Gateway |
|---|---|---|
| ms-usuarios | http://localhost:8082/api/v1/usuarios | http://localhost:8000/api/v1/usuarios |
| ms-denuncias | http://localhost:8081/api/v2/denuncias (requiere JWT) | http://localhost:8000/api/v2/denuncias |
| ms-talleres | http://localhost:8083/api/v2/talleres · [Swagger](http://localhost:8083/swagger-ui.html) | http://localhost:8000/api/v2/talleres |
| ms-polizas | http://localhost:8084/api/v2/polizas · [Swagger](http://localhost:8084/swagger-ui.html) | http://localhost:8000/api/v2/polizas |

En local cada microservicio publica su puerto para poder probarlo directamente. En Swarm solo se publica el gateway.

Cada microservicio tiene **su propia base de datos** (patrón *database per service*). Los contenedores se comunican por nombre de servicio dentro de la red `backend`; por ejemplo, ms-talleres usa `DB_HOST=mysql-talleres`. ms-usuarios y ms-denuncias comparten la variable `JWT_SECRET`: el primero firma el token y el segundo lo valida.

Para detener todo: `docker compose down`, o `docker compose down -v` si además quieres borrar los datos.

---

## 2. Clúster Docker Swarm

### 2.1 Inicializar el clúster (nodo manager)

```bash
cd ms-talleres/swarm
bash scripts/01-iniciar-swarm.sh            # o: bash scripts/01-iniciar-swarm.sh <IP_DEL_MANAGER>
```

El script ejecuta `docker swarm init` y muestra los comandos para unir otros nodos.

### 2.2 Agregar nodos worker y manager

En **cada nodo nuevo** se ejecuta el comando que mostró el script:

```bash
# Unir como WORKER (ejecuta contenedores)
docker swarm join --token SWMTKN-1-xxxx-worker <IP_DEL_MANAGER>:2377

# Unir como MANAGER (además administra el clúster)
docker swarm join --token SWMTKN-1-xxxx-manager <IP_DEL_MANAGER>:2377
```

Si necesitas los tokens de nuevo, ejecútalos en el manager:

```bash
docker swarm join-token worker
docker swarm join-token manager
```

Otros comandos útiles de administración de nodos, también desde un manager:

```bash
docker node ls                              # lista de nodos y su rol
docker node promote <nodo>                  # convierte un worker en manager
docker node demote <nodo>                   # convierte un manager en worker
docker node update --availability drain <nodo>   # vacía un nodo para mantenimiento (sus réplicas se mueven)
docker node update --availability active <nodo>  # lo vuelve a habilitar
```

> **¿Cómo probar con varios nodos?** Con [Play with Docker](https://labs.play-with-docker.com) se pueden crear varias instancias (*Add new instance*). En la primera se ejecuta `01-iniciar-swarm.sh <IP de esa instancia>`, y en las demás se pega el `docker swarm join` correspondiente. En un solo equipo, el clúster funciona igual con un único nodo manager.

### 2.3 Registro de imágenes del clúster

Swarm no construye imágenes: cada nodo las descarga desde un registro. Se crea un registro privado dentro del mismo clúster:

```bash
bash scripts/02-registro-local.sh
bash scripts/03-construir-y-publicar.sh      # build + push de ms-usuarios, ms-denuncias, ms-talleres y ms-polizas
```

Gracias al *routing mesh*, todos los nodos ven el registro en `127.0.0.1:5000`.

### 2.4 Desplegar el stack

```bash
bash scripts/04-desplegar-stack.sh           # crea el Docker secret y ejecuta docker stack deploy
bash scripts/07-estado.sh                    # nodos, servicios, réplicas por nodo y salud
```

Opciones del despliegue:

- `DB_PASSWORD=<clave>` fija la clave de MySQL. Si no se indica, el script genera una aleatoria y la guarda en el secret `siniestrofacil_db_password`.
- `JWT_SECRET=<clave de 32+ caracteres>` fija la clave compartida entre ms-usuarios y ms-denuncias.

Una vez desplegado:

- **API Gateway** (único punto de entrada): **http://localhost:8000**, por ejemplo http://localhost:8000/api/v2/talleres. Por el routing mesh responde en la IP de **cualquier** nodo.
- **Visualizador del clúster**: **http://localhost:8080**, que muestra qué contenedor corre en qué nodo.

Las bases de datos tardan unos segundos en iniciar. Mientras tanto, los microservicios pueden reiniciarse un par de veces hasta que MySQL responda, porque Swarm ignora `depends_on`. Es el comportamiento esperado: la `restart_policy` los vuelve a levantar y el healthcheck evita que reciban tráfico antes de estar listos.

> Si antes desplegaste el stack con la clave `root`, los volúmenes de MySQL conservan esa clave. Elimínalos antes de usar el secret: `bash scripts/08-eliminar-stack.sh && docker volume rm $(docker volume ls -q | grep '^siniestrofacil_datos-')`.

### 2.5 Escalar servicios (réplicas)

```bash
# Escalar hacia arriba: de 3 a 6 réplicas
bash scripts/05-escalar.sh ms-talleres 6

# Generar carga a través del gateway mientras tanto, para comprobar que el servicio sigue respondiendo
bash scripts/06-prueba-carga.sh http://localhost:8000/api/v2/talleres 500 30

# Escalar hacia abajo: de 6 a 2 réplicas
bash scripts/05-escalar.sh ms-talleres 2
bash scripts/06-prueba-carga.sh
```

Es equivalente a ejecutar directamente `docker service scale siniestrofacil_ms-talleres=6`. Cómo leer el resultado de la prueba de carga:

- `HTTP 200`: la petición la atendió alguna réplica.
- `HTTP 429`: el gateway la frenó por exceder el límite de tasa (100 peticiones/s por IP, ráfaga de 200).
- `503` o `000`: el servicio no estuvo disponible. No debería aparecer durante el escalado.

### 2.6 Actualizar sin caída (rolling update) y eliminar el stack

```bash
bash scripts/03-construir-y-publicar.sh v2
TAG=v2 bash scripts/04-desplegar-stack.sh    # reemplaza las réplicas de a una (start-first + healthcheck)
docker service rollback siniestrofacil_ms-talleres   # vuelve a la versión anterior si algo falla

bash scripts/08-eliminar-stack.sh            # docker stack rm (volúmenes y secret se conservan)
docker swarm leave --force                   # sacar el nodo del clúster
```

Si modificas `gateway/nginx.conf`, sube el número de versión (por ejemplo `GATEWAY_CONF_VERSION=3 bash scripts/04-desplegar-stack.sh`; el valor por defecto actual es 2), porque los *configs* de Swarm son inmutables.

---

## 3. Decisiones técnicas del clúster

| Decisión | Configuración | Escalabilidad | Disponibilidad | Mantenibilidad |
|---|---|---|---|---|
| **Réplicas por microservicio** | `replicas: 3` en talleres; `2` en usuarios, denuncias, pólizas y gateway | Se escala horizontalmente con `docker service scale` sin cambiar código | Si se cae una réplica o un nodo completo, las demás siguen atendiendo | El número de réplicas está declarado en el archivo y versionado en Git |
| **API Gateway como único punto de entrada** | nginx publica `8000`; los microservicios no publican puertos | El gateway también escala con réplicas, y Swarm reparte la carga entre las réplicas de cada servicio (VIP) | Si un servicio no responde, el gateway devuelve un `503` controlado en JSON | Un solo lugar para rutas, límites de tasa y logs con `X-Request-Id` |
| **Límite de tasa** | `limit_req` 100 r/s por IP, ráfaga 200 → `429` | Un cliente abusivo no consume la capacidad de los demás | Protege al backend de picos y abusos | Se ajusta en un solo archivo |
| **Healthchecks** | `/actuator/health` en ms-talleres, ms-polizas y ms-denuncias (definido en cada Dockerfile); puerto HTTP en ms-usuarios; `mysqladmin ping` en MySQL | El scheduler solo cuenta como disponibles las réplicas sanas | Swarm reemplaza solo las réplicas *unhealthy* | `docker ps` y `07-estado.sh` muestran la salud de cada contenedor |
| **Rolling update + rollback** | `update_config: parallelism 1, order start-first, failure_action rollback, monitor 30s` | — | Primero se levanta la réplica nueva y, solo cuando está *healthy*, se baja la anterior: no hay caída | Si la versión nueva falla, Swarm vuelve sola a la anterior |
| **Distribución entre nodos** | `placement.preferences: spread node.id` | Las réplicas aprovechan todos los nodos | La caída de un nodo afecta solo a una parte de las réplicas | — |
| **Red overlay** `backend` | `driver: overlay` | Agregar nodos no exige reconfigurar la red | Los servicios se encuentran por nombre (DNS interno), no por IP | Ninguna IP queda fija en la configuración |
| **Política de reinicio** | `restart_policy: on-failure`, `max_attempts: 10` | — | Swarm recrea automáticamente los contenedores que fallan | Limitar los intentos evita bucles infinitos y deja el error visible |
| **Límites de recursos** | `limits: 0.5 CPU / 512 MB`, `reservations: 128 MB`; JVM con `MaxRAMPercentage=75` | El scheduler sabe cuántas réplicas caben en cada nodo | Un servicio con fuga de memoria no puede tumbar el nodo entero | El consumo de cada servicio es predecible |
| **Docker secrets** | Clave de MySQL en el secret `siniestrofacil_db_password`; Spring Boot la lee desde `/run/secrets` (`configtree`) | — | — | La clave no aparece en el archivo, ni en `docker inspect`, ni en variables de entorno, y se cambia sin tocar las imágenes |
| **Base de datos por servicio, fijada al manager** | `placement: node.role == manager` con volumen | Cada microservicio escala de forma independiente | Los datos persisten en un volumen y no se pierden al reiniciar el contenedor | Bajo acoplamiento: un cambio de esquema afecta a un solo servicio |
| **Registro privado en el clúster** | servicio `registry` en `127.0.0.1:5000` | Cualquier nodo nuevo descarga las imágenes por sí solo | — | Las imágenes llevan tag (`latest`, `v2`…) y se puede volver a una versión anterior |
| **Número de managers** | 1 en el laboratorio; 3 o 5 en producción | — | Con 3 managers (consenso Raft) el clúster tolera la caída de 1 manager | Los workers solo ejecutan cargas; los managers solo administran |

**Límites conocidos:**

- MySQL corre en una sola réplica fijada al manager, porque usa volúmenes locales. En producción conviene una base de datos gestionada (por ejemplo, Amazon RDS) o un volumen compartido.
- `JWT_SECRET` todavía se entrega como variable de entorno, porque ms-denuncias tiene la clave escrita en su `application.properties`. Cuando ms-denuncias lea `jwt.secret=${JWT_SECRET}`, también podrá pasar a ser un Docker secret.
