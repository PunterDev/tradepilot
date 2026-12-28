#!/usr/bin/env bash
# Uploads one already encrypted artifact to private S3-compatible storage.

set -Eeuo pipefail
umask 077

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
# shellcheck source=lib.sh
source "$SCRIPT_DIR/lib.sh"

artifact_path="${1:-}"
[[ -n "$artifact_path" && -f "$artifact_path" ]] || backup_die "usage: upload-s3-backup.sh <encrypted-artifact>"
metadata_path="${artifact_path}.metadata.json"
[[ -f "$metadata_path" ]] || backup_die "metadata file is missing for encrypted artifact"
manifest_path="${artifact_path}.completeness.json.age"
[[ -f "$manifest_path" ]] || backup_die "encrypted completeness manifest is missing for encrypted artifact"

backup_require_command python3
python3 "$SCRIPT_DIR/backup_inventory.py" validate-local-upload \
  --archive "$artifact_path" \
  --manifest "$manifest_path" \
  --metadata "$metadata_path"

# No setting grants deletion authority. Reject invalid modes before storage access.
retention_mode="${TRADEPILOT_BACKUP_RETENTION_MODE-disabled}"
retention_days="${TRADEPILOT_BACKUP_RETENTION_DAYS-30}"
[[ "$retention_days" == "30" ]] || backup_die "retention must be exactly 30 days"
case "$retention_mode" in
  disabled|report-only) ;;
  *) backup_die "TRADEPILOT_BACKUP_RETENTION_MODE must be disabled or report-only" ;;
esac

backup_require_command aws
for required in \
  TRADEPILOT_BACKUP_S3_BUCKET \
  AWS_ACCESS_KEY_ID \
  AWS_SECRET_ACCESS_KEY; do
  backup_require_var "$required"
done

export AWS_EC2_METADATA_DISABLED=true
backup_s3_args
prefix="${TRADEPILOT_BACKUP_S3_PREFIX-tradepilot/production/postgres}"
[[ "$prefix" =~ ^[A-Za-z0-9_-]+(/[A-Za-z0-9_-]+)*$ ]] || backup_die "invalid backup prefix"
[[ "$TRADEPILOT_BACKUP_S3_BUCKET" =~ ^[a-z0-9][a-z0-9.-]{1,61}[a-z0-9]$ ]] || backup_die "invalid backup bucket"
artifact_name="$(basename "$artifact_path")"
object_key="${prefix}/${artifact_name}"
metadata_key="${object_key}.metadata.json"
manifest_key="${object_key}.completeness.json.age"
checksum="$(backup_sha256 "$artifact_path")"
size="$(wc -c <"$artifact_path" | tr -d '[:space:]')"
manifest_checksum="$(backup_sha256 "$manifest_path")"
manifest_size="$(wc -c <"$manifest_path" | tr -d '[:space:]')"

python3 - "$metadata_path" "$(basename "$manifest_path")" "$manifest_checksum" "$manifest_size" <<'PY'
import json
import sys

metadata_path, name, checksum, size = sys.argv[1:]
manifest = json.load(open(metadata_path, encoding="utf-8")).get("completenessManifest")
if not isinstance(manifest, dict) or manifest.get("artifact") != name or manifest.get("encryptedSha256") != checksum or manifest.get("encryptedBytes") != int(size):
    raise SystemExit("metadata does not bind the encrypted completeness manifest")
PY

marker_sha256="$(backup_sha256 "$metadata_path")"
aws "${BACKUP_S3_ARGS[@]}" s3api list-objects-v2 --bucket "$TRADEPILOT_BACKUP_S3_BUCKET" \
  --prefix "$object_key" --no-paginate --max-keys 1000 --output json |
  python3 "$SCRIPT_DIR/backup_inventory.py" check-destination \
    --bucket "$TRADEPILOT_BACKUP_S3_BUCKET" --object-key "$object_key"

aws "${BACKUP_S3_ARGS[@]}" s3 cp "$artifact_path" "s3://${TRADEPILOT_BACKUP_S3_BUCKET}/${object_key}" \
  --only-show-errors --metadata "sha256=${checksum}"
aws "${BACKUP_S3_ARGS[@]}" s3 cp "$manifest_path" "s3://${TRADEPILOT_BACKUP_S3_BUCKET}/${manifest_key}" \
  --only-show-errors --metadata "sha256=${manifest_checksum}"
aws "${BACKUP_S3_ARGS[@]}" s3 cp "$metadata_path" "s3://${TRADEPILOT_BACKUP_S3_BUCKET}/${metadata_key}" --only-show-errors

remote_checksum="$(aws "${BACKUP_S3_ARGS[@]}" s3api head-object --bucket "$TRADEPILOT_BACKUP_S3_BUCKET" --key "$object_key" --query 'Metadata.sha256' --output text)"
remote_size="$(aws "${BACKUP_S3_ARGS[@]}" s3api head-object --bucket "$TRADEPILOT_BACKUP_S3_BUCKET" --key "$object_key" --query 'ContentLength' --output text)"
[[ "$remote_checksum" == "$checksum" ]] || backup_die "uploaded artifact checksum metadata mismatch"
[[ "$remote_size" == "$size" ]] || backup_die "uploaded artifact size mismatch"
remote_manifest_checksum="$(aws "${BACKUP_S3_ARGS[@]}" s3api head-object --bucket "$TRADEPILOT_BACKUP_S3_BUCKET" --key "$manifest_key" --query 'Metadata.sha256' --output text)"
remote_manifest_size="$(aws "${BACKUP_S3_ARGS[@]}" s3api head-object --bucket "$TRADEPILOT_BACKUP_S3_BUCKET" --key "$manifest_key" --query 'ContentLength' --output text)"
[[ "$remote_manifest_checksum" == "$manifest_checksum" ]] || backup_die "uploaded completeness manifest checksum metadata mismatch"
[[ "$remote_manifest_size" == "$manifest_size" ]] || backup_die "uploaded completeness manifest size mismatch"

# pipefail and capture prevent publication on any producer or converter failure.
if [[ "$retention_mode" == "report-only" ]]; then
  report="$(python3 "$SCRIPT_DIR/backup_inventory.py" retention \
    --bucket "$TRADEPILOT_BACKUP_S3_BUCKET" --prefix "$prefix" \
    --retention-days "$retention_days" --current-archive "$object_key" \
    --marker-sha256 "$marker_sha256" "${BACKUP_S3_ARGS[@]}" |
    python3 "$SCRIPT_DIR/backup_inventory.py" publish-report --current-archive "$artifact_name")" \
    || backup_die "retention report rejected"
  [[ -n "$report" ]] || backup_die "missing retention report"
  printf '%s\n' "$report"
fi
printf 'Encrypted backup uploaded and checksum metadata verified with deletion disabled: %s\n' "$artifact_name"
