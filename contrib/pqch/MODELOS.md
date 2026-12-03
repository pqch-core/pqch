# PQCH — Contas partilhadas: cofre, herança e família

Três modelos prontos na carteira, para o utilizador comum. São **só código de carteira**: cada
conta é uma árvore P2MR com folhas PQ-script (versão 0xc2) e usa apenas instruções válidas desde o
bloco génesis (`OP_CHECKSIGMLDSA[VERIFY]`, `OP_CHECKSIGSLHDSA[VERIFY]`, `OP_CHECKSEQUENCEVERIFY`).
Não há alteração de consenso.

| Modelo | Chaves | Quem gasta |
| --- | --- | --- |
| **Cofre** | diária (o telemóvel) + emergência (outra carteira, guardada noutro sítio) | a diária, sempre; a de emergência pode retirar tudo a qualquer momento |
| **Herança** | dono + herdeiro | o dono, sempre; o herdeiro só gasta uma moeda que esteja parada há X tempo (3, 6 ou 12 meses) |
| **Família** | 3 membros | quaisquer 2 dos 3, em conjunto |

## Cartões de chave

Ninguém recebe as palavras de outra pessoa. Cada participante cria, a partir das **suas próprias
24 palavras**, um **cartão de chave** com chaves públicas:

- caminho `360h/{0h rede principal | 1h testes}/4h/{k}h`;
- chave Schnorr x-only, chave ML-DSA-44 e chave SLH-DSA-128s (em `…/{k}h/2147483647h`);
- texto `pqchkey1:` + base64 (cerca de 1,9 KB);
- **impressão digital**: os primeiros 8 bytes do hash etiquetado `PQCH/model/v1/card`, em
  `ABCD-EF01-2345-6789`.

A app usa um cartão novo (`k` seguinte) para cada conta. Assim, as contas de uma pessoa não se
ligam umas às outras pelas chaves.

## Contrato

O contrato junta o tipo, a rede, o tempo de espera, um **sal público** de 32 bytes (aleatório) e os
cartões. É texto `pqchctr1:` + base64 (cerca de 4 KB com 2 cartões, 6 KB com 3) e tem a sua própria
impressão digital (`PQCH/model/v1/contract`).

- **Não tem segredos.** Com ele, qualquer pessoa calcula os endereços da conta e vê o saldo, mas
  ninguém gasta.
- **Sem o contrato, as 24 palavras não chegam para encontrar as moedas da conta.** A app obriga a
  confirmar que se guarda uma cópia; cada participante deve guardar a sua (e-mail para si próprio,
  impressão, PQCH Core).
- Todos os participantes devem ver **a mesma impressão digital** do contrato. É o que protege contra
  um cartão trocado pelo caminho. A confirmação é feita por telefone ou presencialmente.
- A app compara o cartão **inteiro** com as suas palavras, chave SLH-DSA incluída. Um cartão com as
  chaves híbridas certas mas outra chave SLH-DSA é recusado («was altered»): sem isto, quem trocasse a
  chave SLH-DSA pelo caminho gastaria pelas folhas SLH-DSA (revisão de 3 dez. 2026).
- Antes de guardar um contrato recebido, a app mostra os termos (papel de cada cartão, espera,
  impressões digitais) e pede confirmação. Uma herança com menos de 90 dias de espera é recusada
  (na testnet, 1 dia).
- Num pedido de pagamento, o troco só é aceite até 10 endereços depois do primeiro não usado da conta;
  mais longe, as apps dos outros membros não o veriam e o saldo «desapareceria».

## A árvore de cada endereço

O endereço `i` de um contrato tem um sal de 16 bytes:
`HMAC-SHA512(sal do contrato, "PQCH/model/v1/salt" ‖ i em 32 bits big endian)[0:16]`.

O sal entra em **todas** as folhas (`<sal> OP_DROP`). Assim, os endereços e os hashes de folha
revelados ao gastar são todos diferentes.

Cada folha híbrida tem uma **gémea SLH-DSA**, com os mesmos signatários e o mesmo prazo, para o dia
em que o ML-DSA for desativado ([SEGURANCA.md](SEGURANCA.md)).

| Modelo | Folhas (pela ordem da árvore) |
| --- | --- |
| Cofre e herança | `A`; `[espera] B`; `A (SLH)`; `[espera] B (SLH)` |
| Família | `0+1`; `0+2`; `1+2`; e as mesmas três em SLH |

- **Folha híbrida:** `<x-only> OP_CHECKSIGVERIFY <ML-DSA> OP_CHECKSIGMLDSA`. Numa folha com dois
  signatários, a primeira termina em `OP_CHECKSIGMLDSAVERIFY`.
- **Espera:** `<sequência> OP_CHECKSEQUENCEVERIFY OP_DROP` no início da folha, com
  `sequência = (1 << 22) | unidades`. O prazo é relativo, por tempo (BIP68), em unidades de 512 s:
  - no máximo 65 535 unidades, ou seja, **388 dias**;
  - conta a partir da confirmação **de cada moeda**, pelo tempo mediano dos últimos 11 blocos;
  - a entrada leva o mesmo valor em `nSequence`; antes do prazo, o nó recusa a transação com
    `non-BIP68-final`.
- No cofre, a espera da chave de emergência é opcional (por omissão, nenhuma). Na herança é
  obrigatória; na família não existe.

### Tamanhos (testemunho por entrada)

| Gasto | Testemunho |
| --- | --- |
| Endereço normal da carteira | 3,9 KB |
| Cofre ou herança, uma chave | ~3,9 KB |
| Família, 2 assinaturas híbridas | ~7,8 KB |
| Família pelas gémeas SLH-DSA | ~16 KB |

Pagar a partir de uma conta de família custa, por isso, cerca do dobro da taxa de um pagamento
normal.

## Pagamentos de família: o pedido de pagamento

Na família, quem propõe assina a sua parte e envia um **pedido de pagamento** ao outro membro
(`pqchreq1:` + base64; 1 entrada ≈ 4 KB). O pedido leva:

- a transação por assinar;
- as moedas gastas (valor e script);
- o índice de cada endereço;
- a folha escolhida e o índice do troco;
- as assinaturas já feitas.

Antes de assinar, a app de quem recebe o pedido mostra o destino, o valor, o troco e a taxa.

- **Um pedido alterado pelo caminho não engana ninguém.** As assinaturas (BIP341) comprometem os
  valores e os scripts de todas as moedas gastas: um valor falso torna-as inválidas. A carteira
  verifica cada entrada com as regras da rede antes de entregar a transação final.
- Só assinam os signatários da folha escolhida. Um terceiro membro não pode acrescentar a sua
  assinatura.

É uma versão mínima de PSBT para estes modelos. O PSBT pós-quântico completo do PQCH Core continua
pendente ([CARTEIRA.md](CARTEIRA.md)).

## Na app Android

Menu **Shared accounts** no ecrã principal:

1. **Send my key card**: mostra o cartão (partilhar ou copiar) e a impressão digital.
2. **Create**: cofre, herança ou família.
   - Cola-se o cartão (ou cartões) dos outros.
   - Na herança, escolhe-se o prazo.
   - A app junta o cartão deste telemóvel e mostra o contrato para partilhar.
3. **Add a contract I received**: o contrato tem de conter um cartão desta carteira.
4. **Na conta**, consoante o papel de quem a abre:
   - **Cofre**, chave diária: *Receive* e *Pay*.
   - **Cofre**, chave de emergência: *Take everything out*, que envia tudo para o saldo normal desta
     carteira.
   - **Herança**, dono: *Receive*, *Pay* e *Renew*.
     - *Renew* envia tudo para um endereço novo da conta, o que recomeça o relógio.
     - A app mostra até quando se deve renovar, com aviso a 30 dias do fim.
   - **Herança**, herdeiro: *Claim the inheritance*. Fica disponível 1 hora depois do prazo
     (margem para o tempo mediano dos blocos) e envia só as moedas que já esperaram o suficiente.
   - **Família**: *Receive*, *Propose a payment* (escolhe-se o outro signatário) e *Sign a payment
     request*.

## Limites (o que estes modelos não fazem)

- **O cofre não trava um ladrão.** Se as chaves do telemóvel forem roubadas, quem mexer primeiro
  nas moedas fica com elas. A chave de emergência serve para retirar tudo depressa, ou se o
  telemóvel se perder. Atrasar ou cancelar um pagamento exigiria *covenants* (ver
  [COFRE.md](COFRE.md)).
- **A herança precisa de renovação.** Uma moeda parada mais do que o prazo pode ser reclamada pelo
  herdeiro, mesmo com o dono vivo. O máximo é 388 dias (limite do BIP68). Para prazos maiores seria
  preciso uma data absoluta (CLTV), que obriga a refazer a conta antes da data.
- **Privacidade.** Num contrato, as chaves de cada participante repetem-se em todos os endereços.
  Ao gastar, revelam-se as chaves da folha usada, e os endereços gastos dessa conta ficam
  ligáveis entre si. Contas diferentes usam cartões diferentes.
- **Fora da carteira de computador por agora.** O PQCH Core ainda não abre estas contas. As mesmas
  funções estão em `src/script/p2mr_models.{h,cpp}`, prontas para lá entrarem.

## Código e testes

- **Regras dos modelos:** `src/script/p2mr_models.{h,cpp}` (árvores, folhas, tamanhos, testemunho).
  Ficam no núcleo comum, para o PQCH Core as poder usar.
- **Núcleo da carteira leve:** `src/pqchwallet/pqchwallet.cpp`, com os métodos `key_card`,
  `contract_create`, `contract_info`, `contract_addresses`, `contract_spend`, `request_info` e
  `request_sign`.
- **App:** `contrib/pqch/android/…/Models.kt` e `ModelsUi.kt`.
- **Teste:** `test/functional/wallet_pqch_models.py`, contra o nó em regtest:
  - cartões determinísticos;
  - cofre: a chave diária paga e a de emergência retira tudo;
  - herança: o pagamento do herdeiro é recusado antes do prazo (`non-BIP68-final`) e aceite depois;
    o dono renova; a gémea SLH-DSA também é válida;
  - família: um membro propõe, o segundo assina, o terceiro não consegue assinar; um pedido de outra
    conta e um pedido truncado são recusados; a conta esvazia-se pelas gémeas SLH-DSA;
  - em todos os casos, o tamanho anunciado é igual ao que o nó mede;
  - erros: contrato de outra rede, cartões repetidos, texto danificado.
