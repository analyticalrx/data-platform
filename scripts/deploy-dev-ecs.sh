#!/usr/bin/env bash
set -euo pipefail

# Build and push the linux/arm64 data-platform image to AWS ECR via Jib (no local Docker required)
# and trigger a rolling deployment on the Dev ECS Fargate Spot service.
# Usage: bash scripts/deploy-dev-ecs.sh [--profile <aws-profile>] [--region <aws-region>]

AWS_PROFILE="${AWS_PROFILE:-boleti-iam}"
AWS_REGION="${AWS_REGION:-us-east-1}"
ACCOUNT_ID="${AWS_ACCOUNT_ID:-209556026827}"
ECR_IMAGE="${ACCOUNT_ID}.dkr.ecr.${AWS_REGION}.amazonaws.com/analyticalrx/data-platform-dev:latest"
ECS_CLUSTER="${ECS_CLUSTER:-analyticalrx-dev}"
ECS_SERVICE="${ECS_SERVICE:-data-platform-dev}"

while [[ $# -gt 0 ]]; do
  case "$1" in
    --profile) AWS_PROFILE="$2"; shift 2 ;;
    --region) AWS_REGION="$2"; shift 2 ;;
    *) echo "Unknown argument: $1" >&2; exit 2 ;;
  esac
done

echo "Logging into ECR (${AWS_REGION}) and building/pushing ${ECR_IMAGE}..."
ECR_PASSWORD="$(aws ecr get-login-password --profile "${AWS_PROFILE}" --region "${AWS_REGION}")"

./mvnw -B compile jib:build \
  -Djib.to.image="${ECR_IMAGE}" \
  -Djib.to.auth.username=AWS \
  -Djib.to.auth.password="${ECR_PASSWORD}"

echo "Triggering rolling deployment on ECS ${ECS_CLUSTER}/${ECS_SERVICE}..."
aws ecs update-service \
  --profile "${AWS_PROFILE}" \
  --region "${AWS_REGION}" \
  --cluster "${ECS_CLUSTER}" \
  --service "${ECS_SERVICE}" \
  --force-new-deployment \
  --query 'service.deployments[0].{status:status,rolloutState:rolloutState}' \
  --output json

echo "Waiting for ECS service to stabilize..."
aws ecs wait services-stable \
  --profile "${AWS_PROFILE}" \
  --region "${AWS_REGION}" \
  --cluster "${ECS_CLUSTER}" \
  --service "${ECS_SERVICE}"

echo "Deployment complete."
