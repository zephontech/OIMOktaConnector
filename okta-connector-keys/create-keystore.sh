#!/bin/sh
set -eu
umask 077

cd "$(dirname "$0")"

for file in okta-client.key okta-client-cert.pem okta-client.p12; do
    if [ -e "$file" ]; then
        printf 'Refusing to overwrite existing file: %s\n' "$file" >&2
        exit 1
    fi
done

# Generate a 2048-bit RSA private key.
openssl genpkey -algorithm RSA \
    -pkeyopt rsa_keygen_bits:2048 \
    -out okta-client.key

# Create the public certificate to upload to Okta.
openssl req -new -x509 \
    -key okta-client.key \
    -out okta-client-cert.pem \
    -days 365 \
    -subj "/CN=Okta OIG connector"

# Package the private key and certificate in a PKCS12 keystore.
openssl pkcs12 -export \
    -inkey okta-client.key \
    -in okta-client-cert.pem \
    -name okta-client \
    -out okta-client.p12
