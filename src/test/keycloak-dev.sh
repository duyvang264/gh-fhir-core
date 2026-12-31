#!/bin/sh
# Run only with a fresh, unpacked development distribution under target/kcdev.
set -eu
cd "$(dirname "$0")/../.."
umask 077
work="$PWD/target/kcdev"
cd "$work"
test -x keycloak-26.8.4/bin/kc.sh
if [ ! -e admin.secret ]; then
  openssl req -x509 -newkey rsa:2048 -nodes -days 3 -subj /CN=127.0.0.1 \
    -addext 'subjectAltName=IP:127.0.0.1' -keyout tls.key -out tls.crt
  keytool -importcert -noprompt -alias local-kc -file tls.crt -keystore trust.p12 -storepass changeit
  openssl rand -hex 24 >admin.secret
fi
export KC_BOOTSTRAP_ADMIN_USERNAME=local-admin
export KC_BOOTSTRAP_ADMIN_PASSWORD=$(cat admin.secret)
exec keycloak-26.8.4/bin/kc.sh start-dev --hostname=https://127.0.0.1:8443 \
  --http-host=127.0.0.1 --http-enabled=false --https-port=8443 \
  --https-certificate-file="$work/tls.crt" --https-certificate-key-file="$work/tls.key"
