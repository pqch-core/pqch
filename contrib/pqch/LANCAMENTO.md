# Guião do lançamento da rede principal — sexta, 27 nov. 2026, 23:00 UTC

Lisboa está em UTC em novembro: 23:00 UTC são 23:00 em Lisboa.

Cada passo diz **quem**, **onde** e **como verificar**. Não se avança para o passo seguinte sem a
verificação do anterior. O ensaio geral de quinta, 26 nov., segue este guião com um génesis de
ensaio numa rede descartável e anota quanto tempo leva cada passo.

**Regra de adiamento.** Se um passo falhar e não houver uma correção segura até **20:00 UTC de
sexta**, não se publica nada. Anuncia-se uma nova data nos canais oficiais e no site. O génesis
ainda não é público, por isso adiar não custa nada.

## Máquinas

| Máquina | SSH | Papel no lançamento |
|---|---|---|
| Âncora (Hostinger) | `ssh root@187.127.89.83` | nó público da rede principal, rede do pool (29340), stratum público (29341); **não mina** |
| VPS pública (Hostinger) | `ssh root@72.61.20.80` | nó público da rede principal; site pqch.org |
| Terceira semente (Hostinger, desde 1 dez. 2026) | `ssh root@88.222.220.65` | nó público da rede principal (`pqchd-main`, CPU limitada a 60% de 1 núcleo, `Nice=10`); **partilha a máquina com a demonstração do Movatic WMS (Docker + Caddy), que tem prioridade**; **não mina** (os termos da Hostinger proíbem minerar); sem testnet |
| Servidor do explorador (casa) | `ssh pqch_explorer@192.168.1.155` | explorador e API `explorer.pqch.org` |
| Kali (casa) | conforme `TESTNET.md` | verificar os binários antes de os instalar nos servidores |
| Server de casa | `ssh server@192.168.1.164` | minera a testnet até às 23:00; depois **minera a rede principal** pelo pool (`minerar_rede_principal.sh`) |
| Kali `sparta` (casa) | `ssh sparta@192.168.1.242` | minera a testnet até às 23:00; depois **minera a rede principal** pelo pool (`minerar_rede_principal.sh`) |
| Mac | — | **continua a minerar a testnet** (mantém a testnet viva para testes) |
| PC principal | — | **só** descarrega o `SHA256SUMS` e assina-o, com `gpg --homedir D:\gnupg-pqch`; nunca descarrega binários |

## Regras que se mantêm

- A RPC nunca fica exposta: só `127.0.0.1`.
- Cópia de segurança ou snapshot antes de mudar cada servidor.
- A chave GPG e a chave Android só existem nas pens D: e E:.
- Nenhuma semente, palavra-passe ou palavra de recuperação na conversa nem em capturas de ecrã.
- Ninguém mina antes das 23:00, mesmo que o código já o permita a partir das 22:50.

---

## Resultado do ensaio geral (26 nov. 2026, 15:00–16:30 UTC)

Génesis de ensaio no ramo `ensaio-genesis` (61553dd, **não fundir**): mensagem «ENSAIO PQCH 26/Nov/2026 - nao e
o genesis real», hora 2026-11-26T15:00:00Z, id `6f4060bc…0208`, versão 1.0.0.

| Passo | Tempo medido | Resultado |
|---|---|---|
| 2. `genesis.py --aplicar` + versão + notas | menos de 1 min | id certo; `pqchd -version` v1.0.0; `getblockhash 0` = id; `initialblockdownload: false` logo no arranque |
| 2. Compilar (máquina de desenvolvimento) | 9 min | sem erros |
| 2. Testes unitários | ~20 min | 385 de 385 (1 ignorado, como sempre) |
| 2. Testes funcionais da lista da CI | 17 min | todos passam; `mining_basic`, `rpc_psbt` e `wallet_sendall` falharam com 6 em paralelo e passaram ao repetir com 3 (carga da máquina, não o génesis) |
| 3. Workflow de release (Linux) | 38 min (15:10–15:48) | verde |
| 3. Workflow de release (Windows) | 36 min (15:48–16:24), depois do Linux (um só runner) | verde; `SHA256SUMS` às 16:25: **75 min no total** |
| 8. Explorador `novo-genesis` | 6 s | snapshot ZFS e cadeia apagada |
| 8. Explorador `tudo` | 4 min | nó v1.0.0, `electrs` (altura 0), backend 200 |
| 8B. Morada na app (Mainnet) | logo a seguir | **Refresh → Receive** deu a morada pela API pública: app, túnel, nginx, `electrs` e nó funcionam juntos |

**O que o ensaio mostrou:**
- O `electrs` arranca logo com um génesis recente (o nó sai do «initial block download» no arranque). O 502 de
  25 nov. era só do génesis provisório antigo.
- O `tudo` do explorador faz `apt upgrade` sozinho (26 pacotes a 26 nov.) e deixa o kernel novo à espera de
  reinício: **não reiniciar antes do lançamento**.
- O `git pull` do `pqch-electrs` pede o token do GitHub: tê-lo à mão e válido na sexta à noite.
- A APK tem de entrar no `SHA256SUMS` **antes** da assinatura GPG (passo 5 reordenado).
- Os artefactos do Actions não se descarregam a partir do ambiente do Claude: o passo 4 (verificar os
  binários) é sempre no Kali.
- Na sexta, o explorador volta primeiro ao ramo `main` (passo 8) e o ramo `ensaio-genesis` é apagado depois do
  lançamento.

Não ensaiado (já preparado ou já provado na testnet): nós públicos (âncora e VPS, `instalar_rede_principal.sh
preparar` a 23–24 nov.), mineradores de casa (`minerar_rede_principal.sh preparar` a 25 nov.), pool da rede
principal (o mesmo código do pool da testnet).

## Antes de sexta (feito até quinta às 18:00)

- [x] Sementes da rede principal no código (`f4cc884`).
- [x] Nós da âncora e da VPS preparados e desligados (`instalar_rede_principal.sh preparar`).
- [x] Explorador: comando `novo-genesis`. Pool: `--rede main`.
- [x] Ferramenta do génesis (`contrib/pqch/genesis.py --verificar`).
- [x] Notas da release 1.0.0 (`contrib/pqch/release-notes.md`, 25 nov.). O número 1.0.0 entra na sexta, com o génesis (passo 2).
- [x] Site: secção de downloads com as ligações da 1.0.0, pronta mas **não publicada** (25 nov., b4beeeabc; liga-se no passo 6).
- [x] A equipa mina como qualquer pessoa (24 nov.); as recompensas vão para uma morada fora das máquinas de teste (passo 9).
- [ ] Carteira **nova** da rede principal no telemóvel (app Android, rede Mainnet), com as 24 palavras só em
      papel. **Não** pode ser a carteira da testnet usada no teste de recuperação cruzada: essas palavras já
      foram escritas no Kali. Tirar dela uma morada `pqc1p…` para as recompensas.
- [x] Server e Kali `sparta` preparados a 25 nov. (server 4 threads, sparta 16, os dois em modo rápido e
      `--exclusivo`; pqch-pool 55ebe27 compilado; `pqchd-main` desligado). Para minerar a rede principal, sem arrancar nada
      (`sudo contrib/pqch/servidor-testes/minerar_rede_principal.sh preparar --pool <pqch-pool> --threads N [--fast]`).
      Server (decidido a 25 nov.): só PQCH da rede principal, com toda a capacidade
      (`--threads max --fast --exclusivo`: às 23:00 para também o P2Pool, o `monerod` e o nó da testnet).
      Kali `sparta`: 16 threads, 14 GB (`--threads max --fast --exclusivo`); clone do pqch em `~/pqch`.
      O Mac fica na testnet.
- [x] Ensaio geral (26 nov., resultado acima). Código congelado às 18:00 de 26 nov. no commit `c319baa` do `main`:
      até ao passo 2 só entram correções a erros graves (e documentação).

---

## Sexta, 27 nov.

### Passo 1 — Manchete (Cesar, até às 10:00)

Escolher uma manchete de jornal **do próprio dia 27 nov.**, no formato
`The Times 27/Nov/2026 <título>`. Só caracteres ASCII: sem acentos nem aspas.

### Passo 2 — Génesis no código (Claude, 10:00–11:00)

```bash
python3 contrib/pqch/genesis.py --verificar       # a ferramenta confere os génesis atuais
python3 contrib/pqch/genesis.py --mensagem "The Times 27/Nov/2026 ..." \
        --hora 2026-11-27T23:00:00Z --aplicar     # bits 0x1e7fffff e 7 PQCH por omissão
```

**Verificar:**
- `git diff` só mostra as três linhas do génesis da rede principal em `src/kernel/chainparams.cpp`;
- o nó compila e arranca na rede principal: `getblockhash 0` igual ao id calculado, `time`
  1795820400, `bits` 1e7fffff, recompensa 7,00000000;
- os testes unitários completos e os testes funcionais da CI passam.

Commit «Main network genesis (27 Nov 2026)» em `main`, e push.


**No mesmo commit** (decidido a 25 nov.: a versão muda com o génesis, para que nenhuma compilação com o
génesis provisório diga 1.0.0 e passe a proteção do serviço `pqchd-main`):
- `CMakeLists.txt`: `CLIENT_VERSION_MAJOR 1`, `MINOR 0`, `BUILD 0`;
- `contrib/pqch/release-notes.md`: trocar `{{GENESIS_HASH}}` pelo hash do génesis novo.

### Passo 3 — Compilar a release (Cesar, 11:00–12:45)

No GitHub: **Actions → PQCH Release → Run workflow**, ramo `main`, com a caixa **release**
marcada. Demora cerca de 75 minutos (medido no ensaio de 26 nov.: Linux 38 min, depois Windows 36 min).

Em paralelo, **Actions → Android** para a APK 1.0.0.

**Verificar:** os workflows ficam verdes e há um rascunho «v1.0.0» em Releases com os ficheiros
Windows e Linux e o `SHA256SUMS`.

### Passo 4 — Verificar os binários (Cesar, no Kali)

```bash
# descarregar os ficheiros do rascunho para uma pasta nova, depois:
sha256sum -c SHA256SUMS                  # todos "OK"
./pqch-1.0.0/bin/pqchd -version | head -1         # "v1.0.0"
```

Arrancar o `pqchd` 1.0.0 na rede principal numa pasta temporária, só para ler o génesis:
`getblockhash 0` tem de ser igual ao id do passo 2.

### Passo 5 — Assinar (Cesar, no PC principal, com as pens das chaves)

Por esta ordem (o ensaio de 26 nov. mostrou que a APK tem de entrar **antes** da assinatura GPG):

1. **APK:** assinar com a chave Android da pen, como na 0.3.6 (comandos em `CARTEIRA-LEVE.md`). O ficheiro tem de se chamar
   exatamente `pqch-wallet-1.0.0.apk`: o botão Android do site liga a esse nome. Juntá-lo ao rascunho e
   acrescentar a sua linha `Get-FileHash` ao `SHA256SUMS`.
2. Confirmar que o `SHA256SUMS` é o **da 1.0.0**: as linhas têm `pqch-1.0.0-…` e `pqch-wallet-1.0.0.apk`.
3. **GPG** (pen D:):

```powershell
gpg --homedir D:\gnupg-pqch --armor --detach-sign --local-user releases@pqch.org SHA256SUMS
gpg --homedir D:\gnupg-pqch --verify SHA256SUMS.asc SHA256SUMS      # "Good signature"
```

4. Juntar o `SHA256SUMS` final e o `SHA256SUMS.asc` ao rascunho. Tirar as pens.

### Passo 6 — Publicar (Cesar, cerca das 20:00)

1. Publicar o rascunho no GitHub, com a etiqueta `v1.0.0`.
2. Ligar os downloads do site (Claude, logo depois do passo 1): no `pqch-explorer`, `site-src/config.json`
   passa a `"release_version": "1.0.0"`, `build.py`, commit e push para o ramo `pqch`. Os cartões passam a
   ligar a `…/releases/download/v1.0.0/pqch-1.0.0-win64-setup.exe` e `…-x86_64-linux-gnu.tar.gz`, e há uma
   ligação para a página da release (APK, pool, SHA256SUMS e assinatura). Preparado a 25 nov. (b4beeeabc);
   até lá os cartões dizem «Disponível no lançamento». Depois, publicar o site:

   ```
   ssh pqch_explorer@192.168.1.155
   ```

   ```bash
   sudo -u pqchbuild git -C /opt/pqch-src/pqch-explorer pull
   sudo /opt/pqch-src/pqch-explorer/deploy/instalar_servidor.sh site
   ```

3. Mensagem curta nos canais: «binários 1.0.0 publicados; a rede arranca às 23:00 UTC».

### Passo 7 — Nós públicos (Cesar com Claude, 20:00–21:30)

Em **cada** nó público, primeiro a âncora e depois a VPS:

```
ssh root@187.127.89.83          # depois: ssh root@72.61.20.80
```

1. Snapshot no painel da Hostinger.
2. Instalar a 1.0.0 assinada, conferida com `gpg --verify` e `sha256sum -c`, em `/usr/local/bin`,
   pelo mesmo procedimento das versões 0.3.x. O nó da testnet volta a arrancar sozinho, e com ele
   o índice e a torneira.
3. Ligar o nó da rede principal:

   ```bash
   bash /root/instalar_rede_principal.sh arrancar
   ```

**Verificar** em cada nó:
- `chain: main`, `blocks: 0`, `bestblockhash` igual ao id do génesis;
- depois de ligados os dois nós: `getconnectioncount` ≥ 1 em cada um, porque se encontram pelas
  sementes fixas;
- a testnet continua a correr: `pqchd-testnet` ativo e altura a subir.

### Passo 8 — Explorador e pool (21:30–22:30)

**Explorador:**

```
ssh pqch_explorer@192.168.1.155
```

```bash
sudo /opt/pqch-src/pqch-explorer/deploy/instalar_servidor.sh novo-genesis   # pede "APAGAR"; tira um snapshot ZFS antes
sudo -u pqchbuild git -C /opt/pqch-src/pqch checkout main   # o ensaio de 26 nov. deixou-o no ramo ensaio-genesis
for r in pqch pqch-electrs pqch-explorer; do sudo -u pqchbuild git -C /opt/pqch-src/$r pull; done
sudo /opt/pqch-src/pqch-explorer/deploy/instalar_servidor.sh tudo
sudo /opt/pqch-src/pqch-explorer/deploy/instalar_servidor.sh estado
```

**Verificar:** `git -C /opt/pqch-src/pqch log --oneline -1` mostra o commit do génesis do passo 2 (não o
`ENSAIO`); `chain: main`, altura 0, o índice responde e o backend devolve 200. O
`explorer.pqch.org` mostra o bloco 0.

**Pool, na âncora:**

```
ssh root@187.127.89.83
```

```bash
git -C <pasta do pqch-pool> pull
sudo <pasta do pqch-pool>/deploy/instalar_pool_testnet.sh --rede main --user pqch \
     --datadir /var/lib/pqch-main --threads 0 --listen --stratum-publico 29341
```

**Verificar:** o serviço `pqch-pool-main` está ativo e as portas 29340 e 29341 aparecem na ufw.

### Passo 8B — Nós dos mineradores da equipa (22:30, server e Kali `sparta`)

**Morada das recompensas (Cesar, no telemóvel, logo que o explorador responda).** A app só mostra a morada
depois de o servidor responder (escolhe a primeira morada não usada), e o índice `electrs` só arranca quando
o nó do explorador sai do «initial block download». Com o génesis provisório isso nunca acontece (visto a
25 nov.: «waiting for bitcoind sync … 0/0 blocks»); com o génesis de 27 nov. (hora 23:00, no futuro) deve
acontecer logo depois do `novo-genesis` e do `tudo`. Confirmar no ensaio de quinta. Na app (Mainnet):
**Refresh → Receive**, copiar a morada `pqc1p…`. Se às 23:00 ainda não houver morada, os mineradores da
equipa arrancam uns minutos depois: não há pressa, a mineração está aberta a todos.

```bash
# server (192.168.1.164) e Kali sparta (192.168.1.242): a 1.0.0 assinada, conferida pelo script
sudo contrib/pqch/servidor-testes/minerar_rede_principal.sh binarios 1.0.0
# os dois:
sudo contrib/pqch/servidor-testes/minerar_rede_principal.sh arrancar-no
```

**Verificar:** `"chain": "main"`, `"blocks": 0` e pelo menos 1 ligação. O server não é a máquina
do explorador: tem o seu próprio nó `pqchd-main`. Ainda ninguém mina.

### Passo 9 — Arranque (23:00)

- **Mineração da equipa** (decidido a 24 nov.): a equipa mina, como qualquer pessoa. Não há
  pré-mineração e a mineração abre para todos à mesma hora.
  - Regra de segurança: as recompensas vão para uma **morada** de uma carteira que não está nas
    máquinas de teste, por exemplo a app Android na rede principal.
  - Os mineradores recebem só essa morada: `--morada pqc1p…` no pool, ou o modo pool da carteira com
    morada.
- Às **23:00:00**, e não antes, os mineradores da equipa arrancam. No server e no Kali `sparta`:
  ```bash
  sudo contrib/pqch/servidor-testes/minerar_rede_principal.sh arrancar --morada pqc1p…
  ```
  O script recusa antes das 23:00 UTC. Para a mineração da testnet dessa máquina (o nó da testnet
  continua), instala o pool da rede principal ligado à âncora (29340) e começa a minerar. No Kali,
  parar também, à mão, a mineração da carteira PQCH-Qt da testnet (separador Mining → Parar) e fechar
  a Monero GUI (o `monerod` dela não é um serviço e o script não o vê). O Mac continua na testnet.
  Voltar atrás: `minerar_rede_principal.sh parar` (volta a minerar a testnet).
- Bloco 1: confirmar que os dois nós públicos e o explorador o veem com o mesmo hash.

**Verificar nos primeiros 30 minutos:**
- os blocos entram;
- a dificuldade sobe, como na simulação de `GENESIS.md`;
- nenhum nó regista `high-hash`, `bad-` ou `checkpoint-mismatch` no `debug.log`.

### Passo 10 — Depois do arranque (23:30)

- Anúncio: «A rede principal está no ar», com o hash do bloco 1 e a ligação ao explorador.
- Vigilância: os primeiros blocos de hora a hora durante 24 h, e o nó Monero e o merged mining
  quando estiverem ligados à rede principal.
- Mudar o pop-up do site: deixa de haver contagem decrescente.

## Se algo correr mal depois das 23:00

- **Erro num nó ou num serviço** (explorador, pool): corrige-se esse serviço; a rede continua.
- **Erro de consenso** (nós a discordar do mesmo bloco): parar a mineração da equipa, recolher o
  `debug.log` dos nós e decidir: uma versão 1.0.1, ou, no pior caso nas primeiras horas, recomeçar
  com um génesis novo. Anuncia-se sempre o que aconteceu, com transparência.

## Depois do lançamento (por fazer)

- **Certificado de assinatura de código Certum Open Source** (shop.certum.eu, «Open Source Code Signing — set», com
  cartão e leitor), em nome do Cesar com o prefixo «Open Source Developer». A chave fica no cartão, fora do PC, como
  as chaves GPG. Depois: assinar `pqch-qt.exe`, os outros executáveis e o instalador no processo de release, e publicar
  uma 1.0.1 para Windows com o mesmo código. Motivo: o Controlo Inteligente de Aplicações do Windows 11 bloqueia o
  `pqch-qt.exe` sem assinatura (teste de 24 nov. 2026). Até lá: nota na página de transferências e
  `INSTALAR-WINDOWS.md` / `WINDOWS-INSTALL.md`.
- **App Android 1.0.1: morada sem servidor.** Hoje os botões Receive e Send ficam desativados enquanto a API
  não responde (a app escolhe a primeira morada não usada). Na 1.0.1: mostrar a primeira morada mesmo sem
  servidor, com um aviso de que pode já ter sido usada. Decidido a 25 nov. 2026: fica para a 1.0.1.
  Feito a 3 dez. 2026: Receive fica sempre ativo; sem servidor mostra a morada do último saldo guardado (ou a
  primeira) com o aviso; com o saldo atualizado volta a mostrar a primeira não usada.
- **Recuperação cruzada Android ↔ PQCH Core** (testnet): adiada para depois do lançamento (decidido a 25 nov.
  2026). Motivo: o restauro com as 24 palavras no telemóvel já foi testado a 22 nov. e as duas carteiras usam o
  mesmo núcleo (`libpqchwallet`). Como fazer: retirar do telemóvel a carteira da Mainnet (palavras em papel),
  testar com uma carteira da testnet criada no Kali, nos dois sentidos, e voltar a restaurar a da Mainnet a
  partir do papel. As palavras da Mainnet nunca são escritas num computador.
- **Linux 1.0.1: atalho PQCH Miner.** No pacote Linux da 1.0.0, `pqch-miner.sh` e `pqch-miner.desktop` ainda
  abriam a testnet. Corrigido em `4646af0` e `a7e3d35` (entra na 1.0.1); até lá o guia de mineração do site manda
  usar `./bin/pqch-qt -minerapp`.
- **Carteira de computador, modo Pool, com nó próprio (1.0.1 ou 1.1).** Hoje o separador Mining, em modo
  Pool, liga-se ao stratum de um nó do pool (por omissão o da âncora, `187.127.89.83:29341`), que prepara os
  blocos com o seu `pqchd`. A carteira já corre um nó completo: deve correr também o nó do pool
  (`pqch-pool --pqch-pool`) ligado ao seu próprio `pqchd`, como no P2Pool, e ligar-se aos outros nós do pool.
  Assim cada minerador da carteira é também um nó que valida e escolhe as transações, e deixa de depender da
  âncora. Decidido a 29 nov. 2026; o minerador simples (`--pqch-miner`) fica para computadores extra.
- **Guarda de versão `ExecStartPre` retirada** de `instalar_rede_principal.sh` e `minerar_rede_principal.sh`
  (falhou na âncora na noite do lançamento e foi apagada à mão em todos os nós). A versão continua a ser
  confirmada por `binarios` e `arrancar-no`.

- **Carteira Android 1.0.1: juntar moedas (consolidação).** Uma morada de mineração recebe uma moeda por
  bloco (centenas por dia com o pool). Enviar a partir dela junta muitas entradas, e cada assinatura pós-quântica
  ocupa vários kB: a transação fica grande e cara, ou passa do tamanho padrão. A 1.0.1 deve ter «Juntar moedas»:
  enviar as moedas maduras para uma morada própria em várias transações de tamanho razoável (por exemplo, até
  50 entradas cada), com a taxa mostrada antes de confirmar. Pedido a 30 nov. 2026.
  Feito a 3 dez. 2026: botão «Join coins» no ecrã principal a partir de 20 moedas gastáveis; até 50 moedas por
  transação (20 com a chave de recuperação SLH-DSA), até 20 transações de cada vez, cada uma para uma morada de
  troco nova da própria carteira; o ecrã de confirmação mostra moedas, transações, taxa total e tamanho. Um
  pagamento normal que passe do tamanho padrão é recusado com a indicação de juntar primeiro. Falta testar na
  testnet com uma carteira de mineração.
- **Carteira Android 1.0.1: sincronização mais leve** (feito em `05b2df1`, falta a versão assinada). Só pede a
  transação de uma moeda enquanto ela pode estar imatura (menos de 720 blocos); pedidos à API a ~8 por segundo, e
  novas tentativas com espera em 429/503. Antes, ao abrir, a carteira de um minerador fazia centenas de pedidos.
- **Carteira Android 1.0.1: contas partilhadas (cofre, herança, família 2 de 3).** Só código de carteira, sem
  mudança de consenso; ver [MODELOS.md](MODELOS.md). Núcleo e teste contra o nó (`wallet_pqch_models.py`) feitos
  em `4c3053a`; ecrãs da app no commit seguinte. Falta: testar na testnet com três telemóveis (cofre, herança com
  o prazo curto de teste, família com pedido partilhado por mensagem) e a revisão de segurança. Decidido a
  30 nov. 2026 entrar na 1.0.1.
- **Carteira Android 1.0.1: saldo mais rápido (3 dez. 2026).** Com a 1.0.0, a carteira de mineração (1 168 moedas)
  levava ~2 minutos a abrir: pedia a transação de cada moeda, um pedido por moeda. Desde `05b2df1` só pede as das
  moedas que ainda podem estar imaturas, e desde `40fb990` lê-as das páginas do histórico do endereço (a primeira
  página já traz as ~40 moedas recentes): ~45 pedidos em vez de ~1 200. Também mostra logo o último saldo guardado
  (cifrado com uma chave derivada das 24 palavras) enquanto o novo carrega; pagar espera pelo saldo atualizado.
- **Carteira Android 1.0.1 instalada no telemóvel do Cesar (3 dez. 2026):** build 26 (commit `5fb9994`), assinada
  com a chave de release (certificado `39863173…d3f2ed`), APK assinado SHA-256 `5EBC9BB0…3A4976`; atualizou por cima
  da 0.3.0 sem pedir as palavras, abriu em ~6 s. O «Join coins» (1 169 moedas) fica para mais tarde, por decisão
  do Cesar. Antes de publicar a 1.0.1: tirar a etiqueta fixa «test version» do fim de Settings (`Ui.kt`).
  Antes, a revisão crítica independente de 3 dez. corrigiu um cartão de chave com a chave SLH-DSA trocada,
  troco escondido em pedidos de pagamento, contrato aceite sem mostrar os termos e o bloqueio a meio de tarefas
  (commits `74e098b`, `5fb9994`).
- **Carteira Android, próxima versão: livro de endereços.** Guardar destinatários com nome para pagamentos
  recorrentes; escolher da lista no ecrã Send em vez de colar o endereço; cifrado no telemóvel como o saldo.
  Pedido a 3 dez. 2026.
- **Terceira semente da rede principal (1 dez. 2026):** `88.222.220.65:29333` entra nas sementes fixas
  (`contrib/seeds/nodes_main.txt` → `src/chainparamsseeds.h`). Instalada com os binários assinados da 1.0.0 e
  `instalar_rede_principal.sh preparar 88.222.220.65 60%`; sincronizou a cadeia toda (6 799 blocos) em ~15 minutos
  com a CPU da VPS em ~41% (nó + WMS), porta 29333 confirmada de fora. Os nós 1.0.0 já a encontram pelas outras
  sementes; a partir da 1.0.1 um nó novo tem três portas de entrada.
- **Limites do servidor ajustados a 30 nov. 2026:** nginx de entrada na âncora com a API a 20 pedidos/s por IP e
  folga 200 (era 10 e 40; `instalar_vps_entrada.sh`, pqch-explorer `65ffae535`); electrs com `--utxos-limit 50000`
  (era 500; `instalar_servidor.sh`, pqch-explorer `205b19616`). Em casa, o telemóvel, o quiosque e o navegador
  saem pelo mesmo IP público e somam no mesmo limite.

## Incidentes depois do lançamento

- **28 nov. 2026, 21:53–22:09 UTC: explorador parado no bloco 2727.** A rede, os nós e o electrs estavam em dia
  (o electrs no 2734); só o backend do explorador falhava uma vez por segundo com `Unexpected non-whitespace
  character after JSON at position 1`, em `BlocksRepository.formatDbBlockIntoExtendedBlock` (`JSON.parse` do
  `fee_span`) chamado por `$handleReorgs`. Causa: o `mysql2` 3.24 lê a marca JSON que a MariaDB põe nos metadados
  das colunas `json` e entrega o `fee_span` já convertido numa lista; o código volta a fazer `JSON.parse` e a lista
  vira o texto `0,0,0,…`. Só aparece quando o backend relê blocos da base de dados (verificação de
  reorganizações), por isso passou nos primeiros 2.727 blocos. Os dados na base de dados estavam bons. Correção:
  `jsonStrings: true` na ligação à base de dados (pqch-explorer `2d1418aa3`), reproduzida antes com MariaDB 10.11
  e o mesmo `mysql2`; instalada com `instalar_servidor.sh backend`, e o backend apanhou o nó em menos de um minuto.
