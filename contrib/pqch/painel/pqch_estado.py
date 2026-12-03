#!/usr/bin/env python3
# Copyright (c) 2026 The PQCH developers
# Distributed under the MIT software license, see the accompanying
# file COPYING or http://www.opensource.org/licenses/mit-license.php.
"""Agente do painel da PQCH: estado desta máquina, só de leitura, para a rede local.

Cada máquina que minera corre um agente; o explorador corre também o painel e os dados da rede.

  GET /estado.json   esta máquina: velocidade de mineração, threads, páginas grandes, temperatura,
                     nó (altura, ligações), serviços, memória, disco
  (só com --explorador)
  GET /rede.json     crescimento da rede (de pqch-crescimento), ranking e a nossa parte
  GET /config.json   lista das máquinas e limites dos alertas (/etc/pqch-painel.json)
  GET /              a página do painel (painel.html)

Não aceita mais nada: não recebe ordens, não muda nada, não mostra segredos (nem IPs de outros nós, nem
ficheiros de carteira, nem o cookie da RPC). Deve ouvir só no IP da rede local (--ligar 192.168.1.x);
nunca abrir esta porta no router.

Instalação: contrib/pqch/painel/instalar_painel.sh (README.md na mesma pasta).
"""
import argparse
import collections
import csv
import datetime
import glob
import json
import os
import re
import socket
import subprocess
import threading
import time
import urllib.request
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

A = None  # argumentos
_cache = {}
_cache_lock = threading.Lock()


def cached(chave, segundos, fn):
    with _cache_lock:
        v = _cache.get(chave)
        if v and time.time() - v[0] < segundos:
            return v[1]
    r = fn()
    with _cache_lock:
        _cache[chave] = (time.time(), r)
    return r


def correr(cmd, timeout=10):
    try:
        return subprocess.run(cmd, capture_output=True, text=True, timeout=timeout).stdout
    except (OSError, subprocess.SubprocessError):
        return ""


def cli(*args):
    out = correr([A.cli, f"-datadir={A.datadir}", *[str(a) for a in args]], timeout=15)
    out = out.strip()
    if not out:
        return None
    try:
        return json.loads(out) if out[:1] in "[{" else out
    except ValueError:
        return None


def ler(caminho, defeito=""):
    try:
        with open(caminho) as f:
            return f.read()
    except OSError:
        return defeito


# ---------------------------------------------------------------- sistema

def temperatura():
    """Temperatura do processador (°C): coretemp «Package id 0», k10temp «Tctl»/«Tdie», ou a maior."""
    melhor, todas = None, []
    for hw in glob.glob("/sys/class/hwmon/hwmon*"):
        nome = ler(hw + "/name").strip()
        if nome not in ("coretemp", "k10temp", "zenpower", "cpu_thermal", "soc_thermal"):
            continue
        for inp in glob.glob(hw + "/temp*_input"):
            try:
                t = int(ler(inp, "0").strip()) / 1000.0
            except ValueError:
                continue
            rot = ler(inp.replace("_input", "_label")).strip()
            todas.append(t)
            if rot in ("Package id 0", "Tctl", "Tdie") and (melhor is None or t > melhor):
                melhor = t
    if melhor is None and todas:
        melhor = max(todas)
    if melhor is None:  # último recurso: zonas térmicas
        for z in glob.glob("/sys/class/thermal/thermal_zone*"):
            if ler(z + "/type").strip() in ("x86_pkg_temp", "cpu-thermal"):
                try:
                    melhor = max(melhor or 0, int(ler(z + "/temp", "0").strip()) / 1000.0)
                except ValueError:
                    pass
    return round(melhor, 1) if melhor is not None else None


def sistema():
    mem = {}
    for l in ler("/proc/meminfo").splitlines():
        k, _, v = l.partition(":")
        mem[k] = int(v.split()[0]) if v.split() else 0
    modelo = ""
    for l in ler("/proc/cpuinfo").splitlines():
        if l.startswith("model name"):
            modelo = l.split(":", 1)[1].strip()
            break
    st = os.statvfs("/")
    return {
        "nome": socket.gethostname(),
        "processador": modelo,
        "threads_logicas": os.cpu_count(),
        "temperatura_c": temperatura(),
        "carga": [float(x) for x in ler("/proc/loadavg", "0 0 0").split()[:3]],
        "ligado_ha_s": int(float(ler("/proc/uptime", "0").split()[0])),
        "memoria_gb": round(mem.get("MemTotal", 0) / 1048576, 1),
        "memoria_livre_gb": round(mem.get("MemAvailable", 0) / 1048576, 1),
        "paginas_grandes": {"total": mem.get("HugePages_Total", 0), "livres": mem.get("HugePages_Free", 0)},
        "disco_livre_pct": round(100.0 * st.f_bavail / st.f_blocks, 1) if st.f_blocks else None,
    }


def servico_ativo(nome):
    return correr(["systemctl", "is-active", nome]).strip() or "desconhecido"


# ---------------------------------------------------------------- mineração (registo do pqch-pool)

RE_HASH = re.compile(r"hashrate (\d+) H/s(?:.*?large pages: dataset (yes|no)(?:, scratchpads (\d+)/(\d+))?)?")
RE_THREADS = re.compile(r"(\d+) (?:miner )?thread\(s\)")


def mineracao():
    svc = A.servico_pool
    if not svc:
        return None
    linhas = correr(["journalctl", "-u", svc, "-n", "4000", "-o", "short-unix", "--no-pager", "-q"], timeout=15).splitlines()
    agora = time.time()
    r = {"servico": svc, "estado": servico_ativo(svc), "hashrate": None, "hashrate_ha_s": None, "threads": None,
         "paginas_grandes_dataset": None, "paginas_grandes_threads": None, "sincronizado": None,
         "ultima_partilha_ha_s": None, "partilhas_1h": 0}
    for l in linhas:
        try:
            t = float(l.split(" ", 1)[0])
        except ValueError:
            continue
        m = RE_HASH.search(l)
        if m:
            r["hashrate"], r["hashrate_ha_s"] = int(m.group(1)), int(agora - t)
            if m.group(2):
                r["paginas_grandes_dataset"] = (m.group(2) == "yes")
            if m.group(3):
                r["paginas_grandes_threads"] = f"{m.group(3)}/{m.group(4)}"
        m = RE_THREADS.search(l)
        if m and ("PQCH miner:" in l or "miner thread(s)" in l):
            r["threads"] = int(m.group(1))
        if "share chain synced" in l:
            r["sincronizado"] = True
        elif "syncing the share chain" in l:
            r["sincronizado"] = False
        if (" by miner " in l) or ("share accepted by the pool" in l):
            r["ultima_partilha_ha_s"] = int(agora - t)
            if agora - t <= 3600:
                r["partilhas_1h"] += 1
    return r


# ---------------------------------------------------------------- nó

def no():
    if not A.datadir:
        return None
    info = cli("getblockchaininfo")
    if not isinstance(info, dict):
        return {"estado": servico_ativo(A.servico_no) if A.servico_no else "sem resposta", "erro": "pqch-cli sem resposta"}
    r = {"estado": servico_ativo(A.servico_no) if A.servico_no else "active", "rede": info.get("chain"),
         "blocos": info.get("blocks"), "cabecalhos": info.get("headers"),
         "a_sincronizar": info.get("initialblockdownload"), "ligacoes": cli("getconnectioncount")}
    if A.explorador:
        tip = cli("getblockheader", info.get("bestblockhash"))
        if isinstance(tip, dict):
            r["ultimo_bloco_ha_s"] = int(time.time() - tip.get("time", time.time()))
        try:
            r["hashrate_rede"] = round(float(cli("getnetworkhashps", 120) or 0))
        except (TypeError, ValueError):
            r["hashrate_rede"] = None
        r["ramos"] = ramos(info.get("blocks"))
    return r


def ramos(altura, janela=1440):
    """Ramos abandonados nas últimas `janela` alturas (~24 h): sinal de reorganizações.

    Um ramo de 1 bloco é normal (dois mineradores acharam um bloco ao mesmo tempo). Mais do que isso
    quer dizer que a cadeia foi reescrita para trás: com um minerador de mais de 50% é o primeiro
    sinal de abuso. Os nós recusam reescrever mais de 60 blocos; um ramo maior fica como inválido.
    """
    tips = cli("getchaintips")
    if not isinstance(tips, list) or altura is None:
        return None
    maior, n, invalidos, onde = 0, 0, 0, None
    for t in tips:
        if t.get("status") == "active" or t.get("height", 0) < altura - janela:
            continue
        if t.get("status") == "invalid":
            invalidos += 1
            continue
        n += 1
        if t.get("branchlen", 0) > maior:
            maior, onde = t.get("branchlen", 0), t.get("height")
    return {"maior_24h": maior, "n_24h": n, "invalidos_24h": invalidos, "altura_maior": onde}


def url_texto(url):
    try:
        with urllib.request.urlopen(url, timeout=5) as f:
            return f.read().decode().strip()
    except Exception:  # noqa: BLE001 - qualquer falha conta como «sem resposta»
        return None


def explorador():
    if not A.explorador:
        return None
    def altura(u):
        v = url_texto(u)
        return int(v) if v and v.isdigit() else None
    return {"electrs": altura("http://127.0.0.1:3000/blocks/tip/height"),
            "backend": altura("http://127.0.0.1:8999/api/v1/blocks/tip/height"),
            "servicos": {s: servico_ativo(s) for s in ("pqchd", "electrs", "pqch-explorer-backend", "nginx")}}


def estado():
    return {"hora": int(time.time()), "sistema": sistema(), "mineracao": mineracao(), "no": no(),
            "explorador": explorador()}


# ---------------------------------------------------------------- rede (dados do pqch-crescimento)

def config():
    try:
        with open(A.config) as f:
            return json.load(f)
    except (OSError, ValueError):
        return {"maquinas": [], "minha_morada": ""}


def rede():
    blocos = []
    cam = os.path.join(A.dados, "blocos.csv")
    if os.path.exists(cam):
        with open(cam, newline="") as f:
            for r in csv.DictReader(f):
                pagos = {}
                for par in filter(None, r["pagos"].split(";")):
                    ad, v = par.split("=")
                    pagos[ad] = float(v)
                txs = r.get("txs")
                blocos.append((int(r["altura"]), int(r["hora"]), pagos, int(txs) if txs not in (None, "") else 0))
    resumos = []
    cr = os.path.join(A.dados, "resumo.csv")
    if os.path.exists(cr):
        with open(cr, newline="") as f:
            resumos = list(csv.DictReader(f))
    minha = config().get("minha_morada", "")
    agora = time.time()

    def curta(ad):
        return ad if ad == minha else f"{ad[:12]}…{ad[-6:]}"

    valor, nblocos, primeiro, ultimo = collections.Counter(), collections.Counter(), {}, {}
    dias = collections.OrderedDict()
    for h, t, pagos, txs in blocos:
        dia = datetime.datetime.fromtimestamp(t, datetime.timezone.utc).strftime("%Y-%m-%d")
        d = dias.setdefault(dia, {"blocos": 0, "carteiras": set(), "novas": 0, "nossos": 0, "transacoes": 0})
        d["blocos"] += 1
        d["transacoes"] += txs
        for ad, v in pagos.items():
            valor[ad] += v
            nblocos[ad] += 1
            if ad not in primeiro:
                primeiro[ad] = (h, t)
                d["novas"] += 1
            ultimo[ad] = (h, t)
            d["carteiras"].add(ad)
            if ad == minha:
                d["nossos"] += 1
    total = sum(valor.values()) or 1
    ult24 = [b for b in blocos if b[1] >= agora - 86400]
    ativas24 = {ad for b in ult24 for ad in b[2]}
    nossos24 = sum(1 for b in ult24 if minha in b[2])
    maior24 = collections.Counter()
    for b in ult24:
        for ad in b[2]:
            maior24[ad] += 1
    return {
        "hora": int(agora),
        "altura": blocos[-1][0] if blocos else None,
        "carteiras_total": len(valor),
        "carteiras_ativas_24h": len(ativas24),
        "carteiras_novas_24h": sum(1 for h, t in primeiro.values() if t >= agora - 86400),
        "blocos_24h": len(ult24),
        "nossos_blocos_24h": nossos24,
        "maior_parte_24h": round(100.0 * maior24.most_common(1)[0][1] / len(ult24), 1) if ult24 else None,
        "maior_carteira_24h": curta(maior24.most_common(1)[0][0]) if ult24 else None,
        "maior_nossa_24h": bool(ult24) and maior24.most_common(1)[0][0] == minha,
        "pqch_minerados": round(total, 2) if valor else 0,
        # Transações além das coinbases (pagamentos entre pessoas); blocos.csv antigos sem a coluna contam 0
        # até a próxima atualização do pqch-crescimento preencher a coluna.
        "transacoes_total": sum(b[3] for b in blocos),
        "transacoes_24h": sum(b[3] for b in ult24),
        "dias": [{"dia": k, "blocos": v["blocos"], "carteiras": len(v["carteiras"]), "novas": v["novas"],
                  "nossos": v["nossos"], "transacoes": v["transacoes"]} for k, v in list(dias.items())[-30:]],
        "historico": [{"hora": r["hora_utc"], "hashrate": float(r["hashrate_hs"] or 0),
                       "nos": float(r["nos_ligados"]) if r.get("nos_ligados") else None}
                      for r in resumos[-24 * 14:]],
        "ranking": [{"carteira": curta(ad), "nossa": ad == minha, "blocos": nblocos[ad], "blocos_24h": maior24[ad],
                     "parte_24h": round(100.0 * maior24[ad] / len(ult24), 1) if ult24 else 0, "pqch": round(v, 2),
                     "parte": round(100.0 * v / total, 1), "primeiro": primeiro[ad][0], "ultimo": ultimo[ad][0],
                     "parada": (agora - ultimo[ad][1]) > 6 * 3600}
                    for ad, v in valor.most_common()],  # todas, da que tem mais PQCH para a que tem menos
        "recentes": [{"carteira": curta(ad), "bloco": h, "hora": t}
                     for ad, (h, t) in sorted(primeiro.items(), key=lambda kv: -kv[1][0])[:6]],
    }


# ---------------------------------------------------------------- HTTP

class Pedido(BaseHTTPRequestHandler):
    server_version = "pqch-estado"
    sys_version = ""

    def log_message(self, *a):  # sem registo de cada pedido
        pass

    def enviar(self, corpo, tipo="application/json; charset=utf-8", codigo=200):
        dados = corpo.encode() if isinstance(corpo, str) else corpo
        self.send_response(codigo)
        self.send_header("Content-Type", tipo)
        self.send_header("Content-Length", str(len(dados)))
        self.send_header("Cache-Control", "no-store")
        self.send_header("Access-Control-Allow-Origin", "*")  # a página do painel vem de outra máquina da rede local
        self.send_header("X-Content-Type-Options", "nosniff")
        self.end_headers()
        self.wfile.write(dados)

    def do_GET(self):
        caminho = self.path.split("?", 1)[0]
        try:
            if caminho == "/estado.json":
                return self.enviar(json.dumps(cached("estado", 5, estado)))
            if A.explorador and caminho == "/rede.json":
                return self.enviar(json.dumps(cached("rede", 60, rede)))
            if A.explorador and caminho == "/config.json":
                return self.enviar(json.dumps(config()))
            if A.explorador and caminho in ("/", "/painel.html"):
                return self.enviar(ler(A.painel, "painel.html em falta"), "text/html; charset=utf-8")
        except Exception as e:  # noqa: BLE001 - o agente nunca deve cair por causa de um pedido
            return self.enviar(json.dumps({"erro": str(e)}), codigo=500)
        self.enviar(json.dumps({"erro": "não existe"}), codigo=404)


def main():
    global A
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--ligar", required=True, help="IP da rede local onde ouvir (ex.: 192.168.1.242)")
    ap.add_argument("--porta", type=int, default=8099)
    ap.add_argument("--servico-pool", default="pqch-pool-main", help="serviço do pqch-pool ('' se não minera)")
    ap.add_argument("--servico-no", default="pqchd-main")
    ap.add_argument("--cli", default="/usr/local/bin/pqch-cli")
    ap.add_argument("--datadir", default="/var/lib/pqch-main", help="pasta do nó ('' se não há nó)")
    ap.add_argument("--explorador", action="store_true", help="servir também a página, /rede.json e /config.json")
    ap.add_argument("--painel", default=os.path.join(os.path.dirname(os.path.abspath(__file__)), "painel.html"))
    ap.add_argument("--config", default="/etc/pqch-painel.json")
    ap.add_argument("--dados", default="/var/lib/pqch-crescimento")
    A = ap.parse_args()
    srv = ThreadingHTTPServer((A.ligar, A.porta), Pedido)
    print(f"pqch-estado a ouvir em http://{A.ligar}:{A.porta}/", flush=True)
    srv.serve_forever()


if __name__ == "__main__":
    main()
