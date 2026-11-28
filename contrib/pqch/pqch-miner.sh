#!/bin/sh
# PQCH one-click mining app on the main network (for the testnet: bin/pqch-qt -testnet -minerapp).
exec "$(dirname "$(readlink -f "$0")")/bin/pqch-qt" -minerapp "$@"
