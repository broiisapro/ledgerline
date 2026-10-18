#!/usr/bin/env bash
#
# HTTP health probe for the Docker images. The eclipse-temurin images ship no curl and no wget, so
# this uses bash's /dev/tcp to speak HTTP/1.0 itself and greps the body for a marker.
#
# Usage: healthcheck <port> [path] [needle]
#   port    the container-local HTTP port to probe (required)
#   path    the request path (default /actuator/health)
#   needle  a substring the response body must contain (default "UP")
set -euo pipefail

port="${1:?usage: healthcheck <port> [path] [needle]}"
path="${2:-/actuator/health}"
needle="${3:-UP}"

exec 3<>"/dev/tcp/127.0.0.1/${port}"
printf 'GET %s HTTP/1.0\r\nHost: 127.0.0.1\r\nConnection: close\r\n\r\n' "${path}" >&3
timeout 5 cat <&3 | grep -q -- "${needle}"
