#!/usr/bin/env bash
#
# Puts the official ISO 20022 schemas of the bank messages Ledgerline writes into build/iso20022/,
# where the schema tests look for them. A file is only accepted if its SHA-256 is the one below.
#
#   ./scripts/fetch-iso20022-xsd.sh
#
# A file that is already there with the right checksum is not downloaded again. iso20022.org can
# refuse downloads made by scripts (HTTP 403). In that case open the address in a browser, save the
# file in build/iso20022/ under the name shown, and run this again: it checks the file the same way.
#
# Licence: the ISO 20022 terms (https://www.iso20022.org/terms-use and
# https://www.iso20022.org/intellectual-property-rights) allow the published material to be used
# and reproduced free of charge. SWIFT, which submitted both messages, adds its own licence, linked
# from the second page: free to use in software that supports the standards, not to be sold, and
# not to be changed and still carry the same name. The official and only up-to-date source is
# https://www.iso20022.org/.
set -euo pipefail

cd "$(dirname "${BASH_SOURCE[0]}")/.."

target="build/iso20022"

# file name, SHA-256, address in the ISO 20022 catalogue
schemas="\
pain.001.001.13.xsd f6ab7c1763c0cf4e6f0fc61eb99e988fe1c243cc56a683ded9d25f71f6b305d9 https://www.iso20022.org/message/23503/download
pacs.008.001.14.xsd e054014aabeb99ba0a59ddaaa9d925eb717f3c75e591551f246bddebc0764306 https://www.iso20022.org/message/23500/download"

sha256() {
  if command -v sha256sum >/dev/null 2>&1; then
    sha256sum < "$1" | cut -d ' ' -f 1
  else
    shasum -a 256 < "$1" | cut -d ' ' -f 1
  fi
}

mkdir -p "${target}"
download="$(mktemp "${target}/.download.XXXXXX")"
trap 'rm -f "${download}"' EXIT

failed=false
while read -r name expected address; do
  file="${target}/${name}"

  if [[ -f "${file}" ]]; then
    actual="$(sha256 "${file}")"
    if [[ "${actual}" == "${expected}" ]]; then
      echo "iso20022: ${name} is already there, checksum ok"
    else
      echo "iso20022: ${file} has the wrong checksum; delete it and run this again" >&2
      echo "iso20022:   expected ${expected}" >&2
      echo "iso20022:   found    ${actual}" >&2
      failed=true
    fi
    continue
  fi

  if ! curl --fail --silent --show-error --location --proto '=https' --proto-redir '=https' \
      --connect-timeout 15 --max-time 120 --output "${download}" "${address}"; then
    echo "iso20022: could not download ${name}" >&2
    echo "iso20022:   open ${address} in a browser, save it as ${file} and run this again" >&2
    failed=true
    continue
  fi
  actual="$(sha256 "${download}")"
  if [[ "${actual}" != "${expected}" ]]; then
    echo "iso20022: the download of ${name} has the wrong checksum and was not kept" >&2
    echo "iso20022:   expected ${expected}" >&2
    echo "iso20022:   found    ${actual}" >&2
    failed=true
    continue
  fi
  # mktemp makes the file private to its owner; a schema is not
  chmod 644 "${download}"
  mv "${download}" "${file}"
  echo "iso20022: ${name} downloaded, checksum ok"
done <<< "${schemas}"

if [[ "${failed}" == true ]]; then
  exit 1
fi
