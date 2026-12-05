#!/bin/bash
set -euo pipefail
source_dir=$(cd "$(dirname "$0")" && pwd)
cd /opt/classboard-relay
network=$(runuser -u classboard-relay -- ./classboard show-network)
read -r bind_ip port public_ip <<< "$network"
exec bash "$source_dir/deploy.sh" "$public_ip" "$bind_ip" "$port"
