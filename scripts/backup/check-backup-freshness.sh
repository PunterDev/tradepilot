#!/usr/bin/env bash
# Fails unless a complete, metadata-bound backup set is within the configured age.

set -Eeuo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
# shellcheck source=lib.sh
source "$SCRIPT_DIR/lib.sh"

backup_require_command aws
backup_require_command python3
backup_require_var TRADEPILOT_BACKUP_S3_BUCKET
backup_s3_args
prefix="$(backup_object_prefix)"
max_age_hours="${TRADEPILOT_BACKUP_MAX_AGE_HOURS:-36}"
[[ "$max_age_hours" =~ ^[1-9][0-9]*$ ]] || backup_die "TRADEPILOT_BACKUP_MAX_AGE_HOURS must be a positive integer"
partial_grace_minutes="${TRADEPILOT_BACKUP_PARTIAL_UPLOAD_GRACE_MINUTES:-0}"
[[ "$partial_grace_minutes" =~ ^[0-9]+$ ]] || backup_die "TRADEPILOT_BACKUP_PARTIAL_UPLOAD_GRACE_MINUTES must be a non-negative integer"

python3 "$SCRIPT_DIR/backup_inventory.py" freshness \
  --bucket "$TRADEPILOT_BACKUP_S3_BUCKET" \
  --prefix "$prefix" \
  --max-age-hours "$max_age_hours" \
  --partial-upload-grace-minutes "$partial_grace_minutes" \
  "${BACKUP_S3_ARGS[@]}"
