# ms-talleres

Microservicio de **SiniestroFácil** que gestiona los talleres en convenio y la **asignación de denuncias** a un taller con cupo disponible. Además del API REST, incluye la **función serverless `asignarTaller`**, que consume la cola SQS donde ms-denuncias publica cada denuncia registrada.

## Stack

Java 21 · Spring Boot 4 (Web MVC, Data JPA, Validation, Actuator) · MySQL 8 (Amazon RDS en AWS; H2 en pruebas) · springdoc-openapi · Docker / Docker Swarm + nginx (API Gateway) · AWS Lambda + API Gateway + SQS + RDS (Serverless Framework v3) · GitHub Actions + GHCR

## Arquitectura en la nube

```
                  x-api-key + plan de uso (throttling)
 Cliente ──HTTPS──► API Gateway ──► Lambda "api" (ms-talleres) ──► Amazon RDS MySQL (db_talleres)
                                        ▲              │
                                        │              │ 1. ¿póliza vigente?  GET /api/v2/polizas/vigencia
                                        │              └──► API Gateway ms-polizas ──► Lambda ms-polizas
                                        │                   (x-api-key de ms-polizas)
                                        │ POST /api/v2/asignaciones
                                        │
 ms-denuncias ──► SQS siniestrofacil-asignaciones-dev ──► Lambda "asignarTaller" (FaaS)
 (productor)            │ 3 recepciones fallidas              (consumidor)
      ▲                 │                                         │
      └─────────────────┼─────────────────────────────────────────┘
        PUT /api/v2/denuncias/folio/{folio}/estado  (ASIGNADA / RECHAZADA, x-api-key de ms-denuncias)
                        ▼
                SQS ...-dev-dlq (mensajes fallidos)
```

1. Cuando un asegurado registra una denuncia, **ms-denuncias** la guarda y publica un mensaje `DENUNCIA_REGISTRADA` en la cola SQS. Responde al cliente de inmediato, sin esperar a que se asigne un taller.
2. SQS invoca la Lambda **`asignarTaller`** con lotes de hasta 5 mensajes.
3. La Lambda llama a ms-talleres a través de **API Gateway** (con API key). Antes de asignar, ms-talleres **consulta a ms-polizas** si el vehículo tiene **póliza vigente**:
   - Si está vigente, asigna automáticamente el taller disponible con más cupos.
   - Si no tiene póliza vigente (sin póliza, vencida o suspendida), responde **422** con el motivo que entrega ms-polizas y **no asigna taller**.
   - Si ms-polizas no responde, responde **503**: la asignación no se hace sin verificar y el mensaje se reintenta.
4. La Lambda **informa el resultado a ms-denuncias** (`PUT /api/v2/denuncias/folio/{folio}/estado`, con su API key):
   - Taller asignado (201) o ya asignado (409) → la denuncia queda **ASIGNADA**.
   - Sin póliza vigente (422 por póliza) → la denuncia queda **RECHAZADA**. Es un resultado de negocio: el mensaje se da por procesado y **no** va a la DLQ.
   - Si ms-denuncias no responde, el mensaje se reintenta (es seguro: el POST responde 409 y el PUT deja el mismo estado). Si responde 404 (el folio no existe allá) se registra y se da por procesado.
5. Si no hay talleres con cupo, si ms-talleres o ms-polizas fallan o si el mensaje viene con datos inválidos, el mensaje vuelve a la cola y se reintenta. Después de 3 recepciones pasa a la **DLQ**, así que ninguna denuncia se pierde en silencio. Si la denuncia llega sin descripción, la Lambda usa un texto por defecto.
6. ms-talleres impide que una denuncia tenga dos asignaciones vigentes, con una restricción `UNIQUE` en la base de datos. Como SQS entrega cada mensaje *al menos una vez*, un mensaje duplicado termina en `409 Conflict` y se da por procesado.

**Requerimiento que resuelve la cola:** la asignación de taller es asíncrona y tolerante a fallos. Un peak de denuncias, por ejemplo después de un temporal, no bloquea al asegurado ni se pierde: la cola absorbe la carga y la Lambda escala según la cantidad de mensajes.

## Estructura

```
├── .github/workflows/ci-cd.yml   Pipeline: CI (test, Docker, Trivy, GHCR) → provisión SQS + RDS → despliegue AWS → verificación
├── infra/aws/provisionar-sqs.sh  Crea/actualiza la cola SQS y su DLQ (idempotente)
├── infra/aws/provisionar-rds.sh  Crea/inicia la base Amazon RDS MySQL (idempotente, opcional)
├── serverless.yml                Lambda api + API Gateway (API key, plan de uso) + Lambda asignarTaller
├── Dockerfile                    Imagen multi-etapa y por capas (JRE Alpine, usuario no root, HEALTHCHECK)
├── swarm/                        docker-compose.yml, docker-stack.yml, API Gateway nginx, scripts y guía de Docker Swarm
└── src/main/java/cl/duoc/siniestrofacil/ms_talleres
    ├── controller/   TallerController, AsignacionController
    ├── service/      Lógica de talleres y asignaciones
    ├── repository/   Spring Data JPA
    ├── model/        Taller (1) ──< Asignacion (N)
    ├── dto/ exception/
    ├── config/       DatosInicialesAws (talleres de ejemplo en el perfil aws)
    └── lambda/       StreamLambdaHandler (API) · AsignacionSqsHandler (FaaS consumidora de SQS)
```

## Ejecución local

```bash
git clone https://github.com/SiniestroFacil6/ms-talleres.git
cd ms-talleres

# MySQL en el puerto 3308 (o ajustar DB_HOST / DB_PORT / DB_USERNAME / DB_PASSWORD)
docker run -d --name mysql-talleres -p 3308:3306 -e MYSQL_ROOT_PASSWORD=root -e MYSQL_DATABASE=db_talleres mysql:8.0

./mvnw clean package            # Windows: .\mvnw clean package
java -jar target/ms-talleres-0.0.1-SNAPSHOT.jar
```

- API: http://localhost:8083/api/v2/talleres
- Swagger UI: http://localhost:8083/swagger-ui.html

- Health: http://localhost:8083/actuator/health

### Con Docker

```bash
docker build -t ms-talleres .
docker run -p 8083:8083 -e DB_HOST=host.docker.internal -e DB_PORT=3308 -e DB_USERNAME=root -e DB_PASSWORD=root ms-talleres
docker ps          # la columna STATUS muestra (healthy) cuando /actuator/health responde UP
```

La imagen se construye en tres etapas:

1. Compila el `.jar` con el JDK.
2. Separa el `.jar` en capas (dependencias, *loader* y aplicación), para que cada build nuevo solo cambie la capa de la aplicación, que pesa unos pocos KB.
3. Lo ejecuta sobre `eclipse-temurin:21-jre-alpine`, con un usuario sin privilegios, `HEALTHCHECK` y la memoria de la JVM ajustada al límite del contenedor (`MaxRAMPercentage`).

La imagen no incluye credenciales: se entregan en tiempo de ejecución.

Para levantar el **sistema completo** (4 microservicios, 4 bases de datos y el API Gateway) con Docker Compose, o desplegarlo en un clúster **Docker Swarm**, ver [`swarm/README.md`](swarm/README.md).

## Endpoints principales

| Método | Ruta | Descripción |
|---|---|---|
| `POST` | `/api/v2/talleres` | Registra un taller (valida el RUT con módulo 11) |
| `GET` | `/api/v2/talleres?comuna=` | Lista talleres |
| `GET` | `/api/v2/talleres/disponibles` | Talleres disponibles y con cupo |
| `GET` | `/api/v2/talleres/{id}/asignaciones` | Asignaciones de un taller |
| `POST` | `/api/v2/asignaciones` | Asigna un taller a una denuncia (automático o a un taller específico) |
| `GET` | `/api/v2/asignaciones?folioDenuncia=` | Busca asignaciones por folio o estado |
| `PATCH` | `/api/v2/asignaciones/{id}/recepcion` | Confirma la recepción del vehículo |
| `PATCH` | `/api/v2/asignaciones/{id}/estado` | Cambia el estado (EN_REPARACION, FINALIZADA, CANCELADA) |

## Pruebas

```bash
./mvnw test
```

Incluye pruebas de:

- Servicios (Mockito), incluida la asignación duplicada por carrera, que responde 409, y la regla de póliza vigente: sin póliza → 422 sin asignar; ms-polizas caído → 503.
- Cliente de ms-polizas (`PolizasClient`): URL y API key, respuesta vigente / no vigente, y 503 ante errores HTTP, sin conexión o respuesta ilegible.
- Controlador (MockMvc).
- Repositorio (H2), incluida la restricción `UNIQUE` del folio vigente.
- La función serverless `AsignacionSqsHandler`: notificación a ms-denuncias (ASIGNADA con 201/409, RECHAZADA sin póliza sin pasar a la DLQ, reintento si ms-denuncias falla, 404 tolerado), lote OK, reintento ante 5xx/422 o error de red, mensajes inválidos que terminan en la DLQ, descripción por defecto y respuesta parcial por lote.

## Pipeline CI/CD (GitHub Actions)

Archivo: `.github/workflows/ci-cd.yml`

| Etapa | Cuándo se ejecuta | Qué hace |
|---|---|---|
| 1. Integración continua | PR a `develop`/`main` y push a `main` | `mvn test`, `mvn package -Plambda` (.jar + .zip para Lambda), lint del Dockerfile (hadolint), `docker build`, escaneo de vulnerabilidades (Trivy) y, en `main`, publica la imagen en `ghcr.io/siniestrofacil6/ms-talleres:<sha>` |
| 2. Provisión cloud | push a `main` o ejecución manual | `provisionar-sqs.sh`: cola SQS + DLQ (visibilidad, retención, redrive). `provisionar-rds.sh`: base MySQL en Amazon RDS (la crea o la inicia si AWS Academy la detuvo) |
| 3. Despliegue continuo | después de la etapa 2 | `serverless deploy`: Lambdas, API Gateway, API key, plan de uso, disparador SQS y conexión a RDS. Luego habilita el disparador SQS si AWS Academy lo dejó deshabilitado |
| 4. Verificación | después de la etapa 3 | Sin API key → **403**; con API key → **200**; mensaje de prueba en SQS → asignación creada (patente con póliza vigente); patente sin póliza → **422** sin asignar; ráfaga de 100 peticiones contra API Gateway (200 / 429) |

El perfil Maven `lambda` solo se usa en el pipeline. Así, el build normal y el `docker build` no generan el `.zip` de Lambda.

### Secrets requeridos

En **Settings → Secrets and variables → Actions → Repository secrets**. Tienen que ser *Repository secrets*: los *Organization secrets* no llegan a repos privados en el plan gratuito.

| Secret | Valor |
|---|---|
| `AWS_ACCESS_KEY_ID` | AWS Academy → AWS Details → AWS CLI |
| `AWS_SECRET_ACCESS_KEY` | ídem |
| `AWS_SESSION_TOKEN` | ídem. **Vence con cada sesión del laboratorio**: hay que actualizarlo antes de desplegar |
| `TALLERES_API_KEY` | Texto libre de **al menos 20 caracteres**. Es la API key del API Gateway |
| `POLIZAS_API_URL` | URL del API Gateway de **ms-polizas**, por ejemplo `https://<id>.execute-api.us-east-1.amazonaws.com/dev` (aparece en el resumen del pipeline de ms-polizas) |
| `POLIZAS_API_KEY` | API key del API Gateway de ms-polizas: el **mismo valor** del secret `POLIZAS_API_KEY` de ese repo |
| `DENUNCIAS_API_URL` | *Opcional*: URL del API Gateway de **ms-denuncias**. La Lambda `asignarTaller` le informa si la denuncia quedó ASIGNADA o RECHAZADA. Sin él, se asigna el taller pero no se actualiza el estado de la denuncia |
| `DENUNCIAS_API_KEY` | *Opcional*: API key del API Gateway de ms-denuncias (el mismo valor que usa ese repo) |
| `TALLERES_DB_PASSWORD` | *Opcional*: clave de la base RDS, de **al menos 8 caracteres**, sin `/`, `@`, `"` ni espacios. Si no existe, la Lambda usa H2 en memoria (modo demo) |

Después de renovar las credenciales, se puede volver a desplegar sin hacer commit: **Actions → Pipeline CI/CD → Run workflow**.

> **AWS Academy deshabilita el disparador SQS** de `asignarTaller` al cerrar cada sesión del laboratorio, y `serverless deploy` no lo vuelve a habilitar. Por eso la etapa 3 incluye el paso *"Habilitar el disparador SQS de asignarTaller"*. Si en una sesión nueva los mensajes quedan esperando en la cola sin ejecutar el pipeline, se habilita a mano desde AWS CloudShell:
>
> ```bash
> UUID=$(aws lambda list-event-source-mappings --function-name ms-talleres-dev-asignarTaller --query 'EventSourceMappings[0].UUID' --output text)
> aws lambda update-event-source-mapping --uuid "$UUID" --enabled --query State --output text
> ```

## Probar en la nube

La URL aparece en el resumen del pipeline (etapa 3) y tiene la forma `https://<id>.execute-api.us-east-1.amazonaws.com/dev`.

```bash
API=https://<id>.execute-api.us-east-1.amazonaws.com/dev
KEY=<valor del secret TALLERES_API_KEY>

curl -i $API/api/v2/talleres                         # 403 Forbidden: API Gateway bloquea sin API key
curl -H "x-api-key: $KEY" $API/api/v2/talleres       # 200 con los 3 talleres de ejemplo

# Flujo asíncrono: publicar un mensaje en la cola (lo mismo que hace ms-denuncias)
COLA=$(aws sqs get-queue-url --queue-name siniestrofacil-asignaciones-dev --query QueueUrl --output text)
aws sqs send-message --queue-url $COLA --message-body \
  '{"tipo":"DENUNCIA_REGISTRADA","folio":"DEMO0001","patenteVehiculo":"ABCD12","descripcion":"Choque por alcance"}'

# Unos segundos después, la Lambda asignarTaller ya creó la asignación
curl -H "x-api-key: $KEY" "$API/api/v2/asignaciones?folioDenuncia=DEMO0001"

# Logs de la función serverless
aws logs tail /aws/lambda/ms-talleres-dev-asignarTaller --since 10m
```

En la consola de AWS, región **us-east-1**:

- **SQS**: las colas `siniestrofacil-asignaciones-dev` y `-dlq`.
- **Lambda**: las funciones `ms-talleres-dev-api` y `ms-talleres-dev-asignarTaller`, con su disparador SQS.
- **API Gateway**: `dev-ms-talleres`, con su API key y su *Usage plan*.
- **CloudWatch Logs**: los logs de ambas funciones.

### Base de datos en la nube

- **Con `TALLERES_DB_PASSWORD`** (recomendado): el pipeline crea una instancia **Amazon RDS MySQL** (`siniestrofacil-talleres-dev`, db.t3.micro). Todas las instancias de la Lambda comparten los mismos datos, así que la función puede escalar a varios contenedores sin inconsistencias. La primera creación tarda entre 5 y 10 minutos. Si AWS Academy detuvo la instancia al cerrar el laboratorio, el pipeline la vuelve a iniciar.
- **Sin el secret** (modo demo): H2 en memoria. Cada contenedor de Lambda tiene sus propios datos, de modo que si la función escala, dos peticiones pueden ver datos distintos.

En ambos casos se cargan 3 talleres de ejemplo cuando la base está vacía.

> **Seguridad en el laboratorio:** las Lambdas corren fuera de una VPC y no tienen IP fija. Por eso la instancia RDS es pública y el puerto 3306 acepta cualquier origen, protegido solo por la clave. En producción, las Lambdas irían dentro de la VPC y el *security group* solo aceptaría tráfico desde ellas (o se usaría RDS Proxy).

## Integración con los demás microservicios

| Microservicio | Puerto | Rol en el flujo |
|---|---|---|
| ms-usuarios | 8082 | Registro y login. Emite el JWT (`JWT_SECRET`) |
| ms-denuncias | 8081 | Registra la denuncia y valida el JWT. **Productor** del mensaje `DENUNCIA_REGISTRADA` en SQS |
| ms-talleres | 8083 | Talleres y asignaciones. Su Lambda `asignarTaller` es el **consumidor** de la cola |
| ms-polizas | 8084 | Pólizas, asegurados y vigencia. Tiene su propio pipeline y se despliega como Lambda + API Gateway (`ms-polizas-dev`). **ms-talleres lo consulta antes de asignar un taller** (`GET /api/v2/polizas/vigencia`): en Swarm por la red interna (`http://ms-polizas:8084`) y en AWS por su API Gateway con API key |

**Contrato del mensaje** que ms-denuncias debe publicar en `siniestrofacil-asignaciones-<stage>`:

```json
{"tipo":"DENUNCIA_REGISTRADA","folio":"A1B2C3D4","rutAsegurado":"19123456-7",
 "patenteVehiculo":"ABCD12","descripcion":"Choque por alcance","comuna":"Santiago",
 "fechaRegistro":"2026-11-28T12:00:00"}
```

Son obligatorios `folio` y `patenteVehiculo` (formato `AB1234` o `ABCD12`). Si faltan, el mensaje termina en la DLQ.

## Flujo de ramas

`feature/*` → PR a `develop` → PR a `main`, que despliega a AWS. Los commits siguen *Conventional Commits* (`feat:`, `fix:`, `ci:`, `docs:`, `test:`, `build:`).
