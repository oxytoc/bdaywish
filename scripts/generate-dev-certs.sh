#!/usr/bin/env bash
#
# Генерация self-signed TLS-сертификатов для ЛОКАЛЬНОЙ разработки (HTTPS на localhost).
# Результат кладётся в папку certs/ и НЕ коммитится (см. .gitignore).
#
# Использование:
#   ./scripts/generate-dev-certs.sh
#   DOMAIN=birthday.localhost ./scripts/generate-dev-certs.sh   # свой локальный домен
#
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
PROJECT_DIR="$(dirname "$SCRIPT_DIR")"
CERT_DIR="$PROJECT_DIR/certs"
DOMAIN="${DOMAIN:-localhost}"
DAYS="${CERT_DAYS:-365}"

if ! command -v openssl >/dev/null 2>&1; then
  echo "Ошибка: openssl не найден в PATH." >&2
  exit 1
fi

mkdir -p "$CERT_DIR"

KEY_FILE="$CERT_DIR/dev-key.pem"
CRT_FILE="$CERT_DIR/dev-cert.pem"
TMP_CONFIG="$(mktemp)"
trap 'rm -f "$TMP_CONFIG"' EXIT

# Конфиг с SAN (subjectAltName) — современные браузеры требуют SAN, а не только CN.
cat > "$TMP_CONFIG" <<EOF
[req]
distinguished_name = dn
x509_extensions = ext
prompt = no

[dn]
CN = $DOMAIN

[ext]
subjectAltName = DNS:localhost,DNS:$DOMAIN,IP:127.0.0.1
basicConstraints = CA:FALSE
keyUsage = digitalSignature, keyEncipherment
extendedKeyUsage = serverAuth
EOF

openssl req -x509 -newkey rsa:2048 -nodes \
  -keyout "$KEY_FILE" \
  -out "$CRT_FILE" \
  -days "$DAYS" \
  -config "$TMP_CONFIG"

chmod 600 "$KEY_FILE"

echo "✓ Dev TLS-сертификаты сгенерированы в $CERT_DIR"
echo "  сертификат: $CRT_FILE"
echo "  ключ:       $KEY_FILE"
echo "  домен(SAN): localhost, $DOMAIN, 127.0.0.1"
echo "  срок действия: $DAYS дней"