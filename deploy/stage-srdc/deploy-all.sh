#!/bin/bash
# Deploys the STAGE stack in dependency order, each part healthy before the next:
#   shared-infra (stage-mongo, stage-redis, stage-db) -> fhir (stage-fhir) -> onauth -> apps -> ml
# The FAIR Data Point and the PPI study stack are deployed separately (README.md).
set -euo pipefail
exec "$(dirname "${BASH_SOURCE[0]}")/deploy.sh" shared-infra fhir onauth apps ml
