#!/usr/bin/env python3
# Copyright (c) 2026 The PQCH developers
# Distributed under the MIT software license, see the accompanying
# file COPYING or http://www.opensource.org/licenses/mit-license.php.
"""Crescimento da rede principal da PQCH, a partir de um nó (a âncora).

Só lê a blockchain pelo pqch-cli: não mexe em carteiras nem precisa de chaves, e não guarda IPs.

  crescimento_rede.py atualizar   lê os blocos novos para blocos.csv e junta uma linha a resumo.csv
                                  (corre de hora a hora com o temporizador pqch-crescimento.timer)
  crescimento_rede.py relatorio   mostra o último resumo, a tabela por dia (com os nós), o ranking das carteiras
                                  e as carteiras mais recentes

Ficheiros (em --dados, por omissão /var/lib/pqch-crescimento):
  blocos.csv   altura, hora (UTC), hash, as moradas pagas na coinbase com o valor (morada=PQCH;...) e txs, as
               transações do bloco além da coinbase (os pagamentos entre pessoas)
  resumo.csv   uma linha por execução: altura, hashrate da rede, ligações do nó, nós da rede (só contagens,
               sem endereços), moradas e blocos

Instalação na âncora: ver contrib/pqch/servidor-testes/README.md (secção «Crescimento da rede»).
"""
import argparse
import collections
import csv
import datetime
import json
import os
import subprocess
import sys
import time

REORG_MARGEM = 12  # os últimos blocos voltam a ler-se em cada atualização, por causa de reorganizações
DIA = 86400


def utc(t):
    return datetime.datetime.fromtimestamp(int(t), datetime.timezone.utc)


class No:
    def __init__(self, cli, datadir, rede):
        self.base = [cli] + ([f"-datadir={datadir}"] if datadir else []) + ([f"-{rede}"] if rede != "main" else [])

    def __call__(self, *args):
        out = subprocess.run(self.base + [str(a) for a in args], check=True, capture_output=True, text=True).stdout
        return json.loads(out) if out.strip()[:1] in "[{" else out.strip()


def ler_blocos(caminho):
    linhas = []
    if os.path.exists(caminho):
        with open(caminho, newline="") as f:
            for r in csv.DictReader(f):
                pagos = {}
                for par in filter(None, r["pagos"].split(";")):
                    a, v = par.split("=")
                    pagos[a] = float(v)
                txs = r.get("txs")
                linhas.append({"altura": int(r["altura"]), "hora": int(r["hora"]), "hash": r["hash"], "pagos": pagos,
                               "txs": int(txs) if txs not in (None, "") else None})
    return linhas


def gravar_blocos(caminho, linhas):
    tmp = caminho + ".tmp"
    with open(tmp, "w", newline="") as f:
        w = csv.writer(f)
        w.writerow(["altura", "hora", "hash", "pagos", "txs"])
        for b in linhas:
            w.writerow([b["altura"], b["hora"], b["hash"], ";".join(f"{a}={v:.8f}" for a, v in sorted(b["pagos"].items())),
                        "" if b.get("txs") is None else b["txs"]])
    os.replace(tmp, caminho)


def atualizar(a, no):
    os.makedirs(a.dados, exist_ok=True)
    cam = os.path.join(a.dados, "blocos.csv")
    blocos = ler_blocos(cam)
    tip = int(no("getblockcount"))
    # Volta a ler os últimos blocos já gravados, para apanhar uma reorganização da cadeia.
    desde = max(1, (blocos[-1]["altura"] + 1 if blocos else 1) - REORG_MARGEM)
    blocos = [b for b in blocos if b["altura"] < desde]
    # Ficheiros de antes da coluna txs: lê o número de transações dos cabeçalhos (rápido, uma vez só).
    for b in blocos:
        if b.get("txs") is None:
            b["txs"] = int(no("getblockheader", b["hash"])["nTx"]) - 1
    for h in range(desde, tip + 1):
        bh = no("getblockhash", h)
        blk = no("getblock", bh, 2)
        pagos = collections.Counter()
        for o in blk["tx"][0]["vout"]:
            ad = o["scriptPubKey"].get("address")
            if ad and o["value"] > 0:
                pagos[ad] += o["value"]
        blocos.append({"altura": h, "hora": blk["time"], "hash": bh, "pagos": dict(pagos), "txs": len(blk["tx"]) - 1})
    gravar_blocos(cam, blocos)

    agora = time.time()
    primeiro = {}
    for b in blocos:
        for ad in b["pagos"]:
            primeiro.setdefault(ad, b["hora"])
    ultimas24 = [b for b in blocos if b["hora"] >= agora - DIA]
    ativas24 = {ad for b in ultimas24 for ad in b["pagos"]}
    novas24 = [ad for ad, t in primeiro.items() if t >= agora - DIA]
    try:
        hashps = float(no("getnetworkhashps", 120))
    except subprocess.CalledProcessError:
        hashps = 0.0
    peers = no("getpeerinfo")
    entrada = sum(1 for p in peers if p.get("inbound"))
    # Nós da rede que este nó conhece (o addrman): só se contam, os endereços não se guardam.
    try:
        conhecidos = no("getnodeaddresses", 0)
    except subprocess.CalledProcessError:
        conhecidos = []
    vistos24 = sum(1 for n in conhecidos if n.get("time", 0) >= agora - DIA)
    linha = {
        "hora_utc": utc(agora).strftime("%Y-%m-%d %H:%M"),
        "altura": tip,
        "hashrate_hs": round(hashps),
        "ligacoes_entrada": entrada,
        "ligacoes_saida": len(peers) - entrada,
        "nos_ligados": len(peers),
        "nos_completos": sum(1 for p in peers if "NETWORK" in p.get("servicesnames", [])),
        "nos_conhecidos": len(conhecidos),
        "nos_vistos_24h": vistos24,
        "moradas_total": len(primeiro),
        "moradas_ativas_24h": len(ativas24),
        "moradas_novas_24h": len(novas24),
        "blocos_24h": len(ultimas24),
        "pqch_minerados": round(sum(v for b in blocos for v in b["pagos"].values()), 8),
        "transacoes_total": sum(b["txs"] or 0 for b in blocos),
        "transacoes_24h": sum(b["txs"] or 0 for b in ultimas24),
    }
    cr = os.path.join(a.dados, "resumo.csv")
    antigas = list(csv.DictReader(open(cr, newline=""))) if os.path.exists(cr) else []
    if antigas and list(antigas[0]) != list(linha):
        # Colunas novas (versão nova do script): reescreve o ficheiro, com as linhas antigas vazias nelas.
        with open(cr + ".tmp", "w", newline="") as f:
            w = csv.DictWriter(f, fieldnames=list(linha), extrasaction="ignore")
            w.writeheader()
            w.writerows(antigas)
        os.replace(cr + ".tmp", cr)
    with open(cr, "a", newline="") as f:
        w = csv.DictWriter(f, fieldnames=list(linha))
        if not antigas:
            w.writeheader()
        w.writerow(linha)
    print(", ".join(f"{k}={v}" for k, v in linha.items()))


def curta(ad):
    return f"{ad[:12]}…{ad[-6:]}"


def hs(v):
    v = float(v)
    return f"{v / 1e6:.2f} MH/s" if v >= 1e6 else f"{v / 1e3:.1f} kH/s" if v >= 1e3 else f"{v:.0f} H/s"


def relatorio(a):
    blocos = ler_blocos(os.path.join(a.dados, "blocos.csv"))
    if not blocos:
        print("Ainda não há dados: corre primeiro «atualizar».")
        return 1
    cr = os.path.join(a.dados, "resumo.csv")
    resumos = list(csv.DictReader(open(cr))) if os.path.exists(cr) else []
    if resumos:
        r = resumos[-1]
        nos = (f"; nós: {r['nos_ligados']} ligados a este nó ({r['ligacoes_entrada']} de entrada, "
               f"{r['ligacoes_saida']} de saída), {r['nos_vistos_24h']} vistos na rede em 24 h"
               if r.get("nos_ligados") else
               f"; ligações do nó: {r['ligacoes_entrada']} de entrada, {r['ligacoes_saida']} de saída")
        print(f"Último resumo ({r['hora_utc']} UTC): bloco {r['altura']}, rede a {hs(r['hashrate_hs'])}, "
              f"{r['moradas_ativas_24h']} carteiras ativas em 24 h ({r['moradas_novas_24h']} novas), "
              f"{r['moradas_total']} desde o lançamento{nos}"
              + (f"; transações (além das coinbases): {r['transacoes_total']} desde o lançamento, "
                 f"{r['transacoes_24h']} em 24 h" if r.get("transacoes_total") else "") + "\n")

    primeiro, ultimo = {}, {}
    nblocos, valor = collections.Counter(), collections.Counter()
    for b in blocos:
        for ad, v in b["pagos"].items():
            primeiro.setdefault(ad, b)
            ultimo[ad] = b
            nblocos[ad] += 1
            valor[ad] += v
    dias = collections.OrderedDict()
    for b in blocos:
        dias.setdefault(utc(b["hora"]).strftime("%Y-%m-%d"), []).append(b)
    pordia = collections.defaultdict(lambda: collections.defaultdict(list))
    for r in resumos:  # médias e máximos de cada dia, das medições de hora a hora
        d = pordia[r["hora_utc"][:10]]
        for k in ("hashrate_hs", "nos_ligados", "nos_vistos_24h"):
            if r.get(k) not in (None, ""):
                d[k].append(float(r[k]))
    print("Por dia (UTC). «nós ligados»: máximo de nós ligados a este nó; «nós vistos»: nós da rede vistos "
          "em 24 h, segundo este nó")
    print(f"{'dia':10} {'blocos':>6} {'carteiras':>9} {'novas':>5} {'maior parte':>11} {'hashrate':>11} "
          f"{'nós ligados':>11} {'nós vistos':>10} {'transações':>10}")
    for dia, bs in list(dias.items())[-a.dias:]:
        val = collections.Counter()
        for b in bs:
            for ad, v in b["pagos"].items():
                val[ad] += v
        novas = sum(1 for ad, b in primeiro.items() if utc(b["hora"]).strftime("%Y-%m-%d") == dia)
        maior = 100 * val.most_common(1)[0][1] / sum(val.values())
        d = pordia.get(dia, {})
        h = d.get("hashrate_hs")
        lig = f"{max(d['nos_ligados']):.0f}" if d.get("nos_ligados") else "—"
        vis = f"{max(d['nos_vistos_24h']):.0f}" if d.get("nos_vistos_24h") else "—"
        print(f"{dia:10} {len(bs):6} {len(val):9} {novas:5} {maior:10.1f}% {hs(sum(h) / len(h)) if h else '—':>11} "
              f"{lig:>11} {vis:>10} {sum(b['txs'] or 0 for b in bs):10}")

    tip = blocos[-1]["altura"]
    total = sum(valor.values())
    print(f"\nRanking das carteiras (blocos 1 a {tip}; cada linha é um endereço, e uma carteira pode ter vários):")
    print(f"{'#':>3} {'blocos':>6} {'PQCH':>11} {'parte':>6} {'1.º bloco':>9} {'último':>7}  carteira")
    for i, (ad, v) in enumerate(valor.most_common(a.ranking), 1):
        print(f"{i:3} {nblocos[ad]:6} {v:11,.2f} {100 * v / total:5.1f}% {primeiro[ad]['altura']:9} "
              f"{ultimo[ad]['altura']:7}  {curta(ad)}")

    print(f"\nCarteiras mais recentes (1.º bloco pago):")
    for ad, b in sorted(primeiro.items(), key=lambda kv: -kv[1]["altura"])[:a.recentes]:
        print(f"  bloco {b['altura']:>7}  {utc(b['hora']).strftime('%Y-%m-%d %H:%M')}  {curta(ad)}")
    return 0


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("acao", choices=["atualizar", "relatorio"])
    ap.add_argument("--dados", default="/var/lib/pqch-crescimento")
    ap.add_argument("--cli", default="/usr/local/bin/pqch-cli")
    ap.add_argument("--datadir", default="/var/lib/pqch-main")
    ap.add_argument("--rede", default="main", choices=["main", "testnet", "regtest"])
    ap.add_argument("--dias", type=int, default=14, help="relatório: quantos dias mostrar")
    ap.add_argument("--recentes", type=int, default=10, help="relatório: quantas carteiras recentes mostrar")
    ap.add_argument("--ranking", type=int, default=30, help="relatório: quantas carteiras mostrar no ranking")
    a = ap.parse_args()
    if a.acao == "atualizar":
        atualizar(a, No(a.cli, a.datadir, a.rede))
        return 0
    return relatorio(a)


if __name__ == "__main__":
    sys.exit(main())
