# Painel da PQCH (rede local)

Um painel para deixar aberto num ecrã: a velocidade de cada máquina e a soma, temperatura, páginas grandes,
nó, explorador, crescimento da rede, ranking das carteiras e alertas. Atualiza sozinho (máquinas a cada 15 s,
rede a cada minuto).

- `pqch_estado.py`: agente só de leitura em cada máquina (porta 8099, só no IP da rede local). No explorador
  serve também a página (`/`), `/rede.json` (de `pqch-crescimento`) e `/config.json` (`/etc/pqch-painel.json`).
- `painel.html`: a página (sem bibliotecas nem pedidos para fora da rede local).
- `instalar_painel.sh`: `agente` | `explorador` | `remover`.
- `minerar-com-painel.ps1`: no Windows, arranca o `pqch-pool.exe --pqch-miner` e responde ao painel em
  `http://localhost:8099/estado.json` (só no próprio PC: sem administrador nem firewall). Na lista das máquinas
  o PC fica com `"url": "http://localhost:8099"`; o painel aberto noutro computador mostra-o como aviso.

```
# em cada máquina que minera
sudo ./instalar_painel.sh agente --ligar 192.168.1.242
# no explorador (precisa também de ../servidor-testes/crescimento_rede.py na mesma pasta)
sudo ./instalar_painel.sh explorador --ligar 192.168.1.155 --morada pqc1p... \
     --servico-pool '' --servico-no pqchd --datadir /srv/pqch --utilizador pqch
```

Abrir `http://192.168.1.155:8099/` no navegador. Para mudar as máquinas ou os limites dos alertas, editar
`/etc/pqch-painel.json` no explorador (sem reiniciar nada). O agente não aceita ordens nem mostra segredos.
Nunca abrir a porta 8099 no router.
