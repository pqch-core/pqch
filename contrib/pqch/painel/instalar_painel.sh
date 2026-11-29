#!/usr/bin/env bash
# Copyright (c) 2026 The PQCH developers
# Distributed under the MIT software license, see the accompanying
# file COPYING or http://www.opensource.org/licenses/mit-license.php.
#
# Instala o painel da PQCH (só de leitura, só na rede local).
#
#   sudo ./instalar_painel.sh agente --ligar 192.168.1.242
#       numa máquina que minera: o agente pqch-estado (porta 8099) com a velocidade, as threads, as páginas
#       grandes, a temperatura e o nó desta máquina.
#       Opções: --servico-pool pqch-pool-main  --servico-no pqchd-main  --datadir /var/lib/pqch-main
#               --utilizador pqch-minerador (o dono do nó, que pode ler o cookie da RPC)
#
#   sudo ./instalar_painel.sh explorador --ligar 192.168.1.155 --morada pqc1p...
#       no explorador: o agente, a página do painel (http://IP:8099/), /rede.json e o registo de hora a hora
#       do crescimento da rede (pqch-crescimento, a partir do nó do explorador). Cria /etc/pqch-painel.json
#       (lista das máquinas e limites dos alertas) se ainda não existir.
#
#   sudo ./instalar_painel.sh remover      desliga e apaga o agente (e o temporizador do crescimento)
#
# Os ficheiros pqch_estado.py, painel.html (e, no explorador, crescimento_rede.py) têm de estar na mesma pasta.
# A porta 8099 só ouve no IP da rede local. Nunca a abras no router.
set -euo pipefail

DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
DEST=/opt/pqch-painel
PORTA=8099
papel="${1:-}"; shift || true
ligar="" servico_pool="pqch-pool-main" servico_no="pqchd-main" datadir="/var/lib/pqch-main" utilizador="pqch-minerador" morada=""

die() { echo "ERRO: $*" >&2; exit 1; }
[[ $EUID -eq 0 ]] || die "corre com sudo"

while [[ $# -gt 0 ]]; do
    case "$1" in
        --ligar) ligar="$2"; shift 2 ;;
        --servico-pool) servico_pool="$2"; shift 2 ;;
        --servico-no) servico_no="$2"; shift 2 ;;
        --datadir) datadir="$2"; shift 2 ;;
        --utilizador) utilizador="$2"; shift 2 ;;
        --morada) morada="$2"; shift 2 ;;
        *) die "opção desconhecida: $1" ;;
    esac
done

if [[ "$papel" == "remover" ]]; then
    systemctl disable --now pqch-estado.service pqch-crescimento.timer 2>/dev/null || true
    rm -f /etc/systemd/system/pqch-estado.service
    systemctl daemon-reload
    echo "Agente removido. (Ficam /opt/pqch-painel, /etc/pqch-painel.json e os dados em /var/lib/pqch-crescimento.)"
    exit 0
fi
[[ "$papel" == "agente" || "$papel" == "explorador" ]] || die "uso: $0 agente|explorador|remover --ligar IP [...]"
[[ "$ligar" =~ ^(10|172|192)\.[0-9]+\.[0-9]+\.[0-9]+$ ]] || die "--ligar tem de ser o IP desta máquina na rede local (ex.: 192.168.1.242)"
ip -4 -o addr show | grep -q " $ligar/" || die "$ligar não é um IP desta máquina (ver: ip -4 addr)"
id "$utilizador" >/dev/null 2>&1 || die "o utilizador $utilizador não existe (é o dono do nó; ver --utilizador)"
for f in pqch_estado.py painel.html; do [[ -f "$DIR/$f" ]] || die "falta $DIR/$f"; done

if [[ "$papel" == "explorador" ]]; then
    [[ "$morada" =~ ^pqc1p[0-9a-z]{50,}$ ]] || die "--morada: a morada de recompensas (pqc1p...) é obrigatória no explorador"
    [[ -f "$DIR/crescimento_rede.py" ]] || die "falta $DIR/crescimento_rede.py (contrib/pqch/servidor-testes/)"
fi

echo "== 1. Ficheiros em $DEST"
install -d -m 755 "$DEST"
install -m 755 "$DIR/pqch_estado.py" "$DEST/pqch_estado.py"
install -m 644 "$DIR/painel.html" "$DEST/painel.html"

extra=""
if [[ "$papel" == "explorador" ]]; then
    echo "== 2. Registo do crescimento da rede (a partir deste nó), de hora a hora"
    install -m 755 "$DIR/crescimento_rede.py" /usr/local/bin/pqch-crescimento
    cat > /etc/systemd/system/pqch-crescimento.service <<EOF
[Unit]
Description=PQCH: registo do crescimento da rede principal
After=${servico_no}.service

[Service]
Type=oneshot
User=${utilizador}
StateDirectory=pqch-crescimento
ExecStart=/usr/local/bin/pqch-crescimento atualizar --datadir ${datadir}
Nice=15
NoNewPrivileges=yes
ProtectHome=yes
PrivateTmp=yes
EOF
    cat > /etc/systemd/system/pqch-crescimento.timer <<'EOF'
[Unit]
Description=PQCH: registo do crescimento da rede, de hora a hora

[Timer]
OnCalendar=hourly
Persistent=true
RandomizedDelaySec=300

[Install]
WantedBy=timers.target
EOF
    if [[ ! -f /etc/pqch-painel.json ]]; then
        cat > /etc/pqch-painel.json <<EOF
{
  "minha_morada": "${morada}",
  "maquinas": [
    { "nome": "explorador", "url": "http://${ligar}:${PORTA}" },
    { "nome": "sparta", "url": "http://192.168.1.242:${PORTA}" },
    { "nome": "hpnote", "url": "http://192.168.1.157:${PORTA}" },
    { "nome": "server", "url": "http://192.168.1.164:${PORTA}" },
    { "nome": "Ryzen (PC)", "url": "http://localhost:${PORTA}", "nota": "Windows: minerar-com-painel.ps1 (só responde no próprio PC)" }
  ],
  "alertas": {
    "temperatura_aviso": 85, "temperatura_critica": 95, "queda_velocidade": 0.25, "sem_partilha_min": 30,
    "bloco_parado_aviso_min": 10, "bloco_parado_critico_min": 30, "disco_livre_minimo_pct": 10, "concentracao_pct": 50
  }
}
EOF
        chmod 644 /etc/pqch-painel.json
        echo "   criado /etc/pqch-painel.json (edita-o para mudar as máquinas ou os limites)"
    else
        echo "   /etc/pqch-painel.json já existe: fica como está"
    fi
    extra="--explorador --painel ${DEST}/painel.html --config /etc/pqch-painel.json --dados /var/lib/pqch-crescimento"
fi

echo "== 3. Serviço pqch-estado (porta ${PORTA}, só em ${ligar})"
cat > /etc/systemd/system/pqch-estado.service <<EOF
[Unit]
Description=PQCH: agente do painel (estado desta máquina, só de leitura, rede local)
After=network-online.target ${servico_no}.service
Wants=network-online.target

[Service]
User=${utilizador}
SupplementaryGroups=systemd-journal
ExecStart=/usr/bin/python3 ${DEST}/pqch_estado.py --ligar ${ligar} --porta ${PORTA} --servico-pool '${servico_pool}' --servico-no ${servico_no} --datadir ${datadir} ${extra}
Restart=always
RestartSec=10
Nice=10
NoNewPrivileges=yes
ProtectSystem=strict
ProtectHome=yes
PrivateTmp=yes
ProtectKernelTunables=yes
ProtectControlGroups=yes
RestrictAddressFamilies=AF_INET AF_INET6 AF_UNIX
MemoryMax=200M

[Install]
WantedBy=multi-user.target
EOF
systemctl daemon-reload
systemctl enable pqch-estado.service
systemctl restart pqch-estado.service   # também quando já estava a correr (definições novas)
if [[ "$papel" == "explorador" ]]; then
    systemctl enable --now pqch-crescimento.timer
    echo "   primeira leitura do crescimento (a cadeia toda; pode demorar alguns minutos)..."
    systemctl start pqch-crescimento.service || echo "   AVISO: a primeira leitura falhou; ver journalctl -u pqch-crescimento"
fi

if command -v ufw >/dev/null && ufw status | grep -q "Status: active"; then
    rede="${ligar%.*}.0/24"
    echo "== 4. Firewall da máquina (ufw): porta ${PORTA} só para ${rede}"
    ufw allow from "$rede" to any port "$PORTA" proto tcp comment "pqch-estado (rede local)" >/dev/null
else
    echo "== 4. Firewall da máquina: ufw desligado; nada a mudar (a porta só ouve em ${ligar})"
fi

sleep 2
echo "== Estado"
systemctl is-active pqch-estado.service
if curl -fsS -m 10 "http://${ligar}:${PORTA}/estado.json" >/dev/null; then
    echo "OK: http://${ligar}:${PORTA}/estado.json responde"
else
    echo "AVISO: sem resposta; ver journalctl -u pqch-estado -n 30"
fi
[[ "$papel" == "explorador" ]] && echo "Painel: abre http://${ligar}:${PORTA}/ no navegador do teu PC."
exit 0
