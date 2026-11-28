#!/usr/bin/env bash
# ============================================================
# Provisiona la infraestructura de mensajeria de SiniestroFacil en AWS:
#   - siniestrofacil-asignaciones-<stage>-dlq : cola de mensajes fallidos (DLQ)
#   - siniestrofacil-asignaciones-<stage>     : cola principal (ms-denuncias -> Lambda asignarTaller)
#
# Es idempotente: si las colas ya existen solo actualiza su configuracion.
# Uso:  bash infra/aws/provisionar-sqs.sh [stage]     (por defecto: dev)
# Requiere AWS CLI con credenciales validas (en el pipeline las entrega
# aws-actions/configure-aws-credentials) y jq.
# ============================================================
set -euo pipefail

STAGE="${1:-dev}"
REGION="${AWS_REGION:-us-east-1}"
COLA="siniestrofacil-asignaciones-${STAGE}"
DLQ="${COLA}-dlq"

echo ">> Region: ${REGION} | Stage: ${STAGE}"

echo ">> Creando/verificando DLQ ${DLQ}"
DLQ_URL=$(aws sqs create-queue --region "$REGION" --queue-name "$DLQ" --query QueueUrl --output text)
aws sqs set-queue-attributes --region "$REGION" --queue-url "$DLQ_URL" \
  --attributes '{"MessageRetentionPeriod":"1209600"}'
DLQ_ARN=$(aws sqs get-queue-attributes --region "$REGION" --queue-url "$DLQ_URL" \
  --attribute-names QueueArn --query Attributes.QueueArn --output text)

echo ">> Creando/verificando cola ${COLA}"
COLA_URL=$(aws sqs create-queue --region "$REGION" --queue-name "$COLA" --query QueueUrl --output text)

# VisibilityTimeout (60 s) debe ser mayor que el timeout de la Lambda consumidora (30 s).
# Tras 3 recepciones fallidas el mensaje pasa a la DLQ.
ATRIBUTOS=$(jq -cn --arg dlq "$DLQ_ARN" '{
  VisibilityTimeout: "60",
  MessageRetentionPeriod: "345600",
  ReceiveMessageWaitTimeSeconds: "20",
  RedrivePolicy: ({deadLetterTargetArn: $dlq, maxReceiveCount: 3} | tojson)
}')
aws sqs set-queue-attributes --region "$REGION" --queue-url "$COLA_URL" --attributes "$ATRIBUTOS"

aws sqs tag-queue --region "$REGION" --queue-url "$DLQ_URL" --tags Proyecto=SiniestroFacil,Stage="$STAGE"
aws sqs tag-queue --region "$REGION" --queue-url "$COLA_URL" --tags Proyecto=SiniestroFacil,Stage="$STAGE"

COLA_ARN=$(aws sqs get-queue-attributes --region "$REGION" --queue-url "$COLA_URL" \
  --attribute-names QueueArn --query Attributes.QueueArn --output text)

echo ">> Cola lista:  ${COLA_URL}"
echo ">> DLQ lista:   ${DLQ_URL}"

# Salidas para los siguientes pasos de GitHub Actions
if [ -n "${GITHUB_OUTPUT:-}" ]; then
  {
    echo "cola_url=${COLA_URL}"
    echo "cola_arn=${COLA_ARN}"
    echo "dlq_url=${DLQ_URL}"
  } >> "$GITHUB_OUTPUT"
fi
if [ -n "${GITHUB_STEP_SUMMARY:-}" ]; then
  {
    echo "### Infraestructura SQS provisionada"
    echo "| Recurso | URL |"
    echo "|---|---|"
    echo "| Cola principal | \`${COLA_URL}\` |"
    echo "| Cola de fallidos (DLQ) | \`${DLQ_URL}\` |"
  } >> "$GITHUB_STEP_SUMMARY"
fi
