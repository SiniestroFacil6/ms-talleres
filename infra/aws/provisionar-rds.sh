#!/usr/bin/env bash
# ============================================================
# Provisiona la base de datos de ms-talleres en Amazon RDS (MySQL 8):
#   - Security group  siniestrofacil-rds-<stage>       (puerto 3306)
#   - Instancia RDS   siniestrofacil-talleres-<stage>  (db.t3.micro, 20 GB, sin Multi-AZ)
#
# Por que RDS: en Lambda cada contenedor es independiente. Con H2 en memoria, si la funcion
# "api" escala a varios contenedores, cada uno tendria SUS propios datos. Con RDS todas las
# instancias comparten la misma base y el sistema escala sin perder consistencia.
#
# Es idempotente: si la instancia existe la reutiliza, y si esta detenida (AWS Academy detiene
# los recursos al terminar la sesion del laboratorio) la vuelve a iniciar.
#
# Uso:  DB_PASSWORD=<clave> bash infra/aws/provisionar-rds.sh [stage]     (por defecto: dev)
# Si DB_PASSWORD esta vacia no se crea nada y la Lambda usa H2 en memoria (modo demo).
#
# Nota de seguridad (laboratorio): las Lambdas corren fuera de una VPC y no tienen IP fija,
# por eso la instancia es publica y el puerto 3306 se abre a 0.0.0.0/0, protegido solo por la
# clave. En produccion las Lambdas irian dentro de la VPC y el security group solo aceptaria
# trafico desde el security group de las Lambdas (o se usaria RDS Proxy).
# ============================================================
set -euo pipefail

STAGE="${1:-dev}"
REGION="${AWS_REGION:-us-east-1}"
INSTANCIA="siniestrofacil-talleres-${STAGE}"
SG_NOMBRE="siniestrofacil-rds-${STAGE}"
DB_NAME="db_talleres"
DB_USER="${DB_USERNAME:-admin}"

salida() {
  if [ -n "${GITHUB_OUTPUT:-}" ]; then echo "$1=$2" >> "$GITHUB_OUTPUT"; fi
}

if [ -z "${DB_PASSWORD:-}" ]; then
  echo ">> DB_PASSWORD no definida: se omite RDS y la Lambda usara H2 en memoria (modo demo)."
  salida modo h2
  if [ -n "${GITHUB_STEP_SUMMARY:-}" ]; then
    echo "### Base de datos: H2 en memoria (modo demo, sin el secret TALLERES_DB_PASSWORD)" >> "$GITHUB_STEP_SUMMARY"
  fi
  exit 0
fi

echo ">> Region: ${REGION} | Stage: ${STAGE} | Instancia: ${INSTANCIA}"

# ---------- Security group en la VPC por defecto ----------
VPC_ID=$(aws ec2 describe-vpcs --region "$REGION" --filters Name=isDefault,Values=true \
  --query 'Vpcs[0].VpcId' --output text)
SG_ID=$(aws ec2 describe-security-groups --region "$REGION" \
  --filters Name=group-name,Values="$SG_NOMBRE" Name=vpc-id,Values="$VPC_ID" \
  --query 'SecurityGroups[0].GroupId' --output text)
if [ "$SG_ID" = "None" ] || [ -z "$SG_ID" ]; then
  echo ">> Creando security group ${SG_NOMBRE}"
  SG_ID=$(aws ec2 create-security-group --region "$REGION" --vpc-id "$VPC_ID" \
    --group-name "$SG_NOMBRE" --description "MySQL de ms-talleres (${STAGE})" \
    --query GroupId --output text)
  aws ec2 authorize-security-group-ingress --region "$REGION" --group-id "$SG_ID" \
    --protocol tcp --port 3306 --cidr 0.0.0.0/0
fi
echo ">> Security group: ${SG_ID}"

# ---------- Instancia RDS ----------
ESTADO=$(aws rds describe-db-instances --region "$REGION" --db-instance-identifier "$INSTANCIA" \
  --query 'DBInstances[0].DBInstanceStatus' --output text 2>/dev/null || echo "no-existe")
echo ">> Estado actual: ${ESTADO}"

case "$ESTADO" in
  no-existe)
    echo ">> Creando la instancia (la primera vez tarda entre 5 y 10 minutos)"
    aws rds create-db-instance --region "$REGION" \
      --db-instance-identifier "$INSTANCIA" \
      --engine mysql \
      --db-instance-class db.t3.micro \
      --allocated-storage 20 \
      --storage-type gp2 \
      --master-username "$DB_USER" \
      --master-user-password "$DB_PASSWORD" \
      --db-name "$DB_NAME" \
      --vpc-security-group-ids "$SG_ID" \
      --publicly-accessible \
      --no-multi-az \
      --backup-retention-period 0 \
      --tags Key=Proyecto,Value=SiniestroFacil Key=Stage,Value="$STAGE" >/dev/null
    ;;
  stopped)
    echo ">> La instancia estaba detenida: iniciandola"
    aws rds start-db-instance --region "$REGION" --db-instance-identifier "$INSTANCIA" >/dev/null
    ;;
  stopping)
    echo ">> La instancia se esta deteniendo: se espera y luego se inicia"
    aws rds wait db-instance-stopped --region "$REGION" --db-instance-identifier "$INSTANCIA" || true
    aws rds start-db-instance --region "$REGION" --db-instance-identifier "$INSTANCIA" >/dev/null
    ;;
esac

echo ">> Esperando a que la instancia quede disponible..."
aws rds wait db-instance-available --region "$REGION" --db-instance-identifier "$INSTANCIA"

ENDPOINT=$(aws rds describe-db-instances --region "$REGION" --db-instance-identifier "$INSTANCIA" \
  --query 'DBInstances[0].Endpoint.Address' --output text)
DB_URL="jdbc:mysql://${ENDPOINT}:3306/${DB_NAME}?createDatabaseIfNotExist=true&serverTimezone=America/Santiago&sslMode=REQUIRED"

echo ">> RDS listo: ${ENDPOINT}"
salida modo rds
salida db_url "$DB_URL"
salida db_username "$DB_USER"
salida db_endpoint "$ENDPOINT"

if [ -n "${GITHUB_STEP_SUMMARY:-}" ]; then
  {
    echo "### Base de datos provisionada (Amazon RDS MySQL)"
    echo "| Recurso | Valor |"
    echo "|---|---|"
    echo "| Instancia | \`${INSTANCIA}\` (db.t3.micro) |"
    echo "| Endpoint | \`${ENDPOINT}\` |"
    echo "| Security group | \`${SG_ID}\` |"
  } >> "$GITHUB_STEP_SUMMARY"
fi
