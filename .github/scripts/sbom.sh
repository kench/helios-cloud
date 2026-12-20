#!/bin/sh
# Writes the CycloneDX SBOMs: cdk/sbom.cdx.json (the CDK app and every npm package in its
# package-lock.json) and lambda/sbom.cdx.json (the Lambdas and every Maven package on their
# runtime classpaths, the jars in the Lambda zips). The console is in helios-console's own SBOM.
# Run it from the repository's root after changing cdk/package*.json or the Lambdas' Gradle files,
# and commit the result; the SBOM workflow checks both are current.
#
# Needs npm, jq and a Java 25 JDK. It runs @cyclonedx/cyclonedx-npm at the version below with npx
# (from the lock file only) and the CycloneDX Gradle plugin at the version in
# lambda/gradle/libs.versions.toml. The output is reproducible: no serial number or timestamp, and
# the npm version that ran it is left out.
set -eu

CYCLONEDX_NPM_VERSION=7.0.1

root=$(pwd)
trap 'rm -f "$root/cdk/sbom.cdx.tmp.json"' EXIT

(
    cd cdk
    npx --yes "@cyclonedx/cyclonedx-npm@$CYCLONEDX_NPM_VERSION" --package-lock-only \
        --spec-version 1.6 --output-reproducible --output-format JSON -o sbom.cdx.tmp.json
    jq 'del(.metadata.tools.components[] | select(.type == "application" and .name == "npm"))' \
        sbom.cdx.tmp.json >sbom.cdx.json
)

(
    cd lambda
    ./gradlew --no-daemon --quiet cyclonedxBom
    jq 'del(.serialNumber, .metadata.timestamp)' build/reports/cyclonedx/bom.json >sbom.cdx.json
)

for sbom in cdk/sbom.cdx.json lambda/sbom.cdx.json; do
    if grep -qF "$root" "$sbom"; then
        echo "$sbom still names this checkout's path" >&2
        exit 1
    fi
done
