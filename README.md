<div align="center">

# Companheiro de IA para Minecraft

**Um segundo jogador, controlado por IA, que entende o que você pede em português e vai até o fim sozinho.**

![Minecraft 26.1.2](https://img.shields.io/badge/Minecraft-26.1.2-3a7d34)
![NeoForge 26.1.2.130](https://img.shields.io/badge/NeoForge-26.1.2.130-d7742f)
![Java 25](https://img.shields.io/badge/Java-25-2f6db5)
![Licença MIT](https://img.shields.io/badge/licen%C3%A7a-MIT-555555)
[![Versão beta 1.0](https://img.shields.io/badge/vers%C3%A3o-beta%201.0-b8860b)](../../releases)

[O que ele faz](#o-que-ele-faz) · [Resultados](#resultados) · [Como funciona](#como-funciona) · [Instalar](#instalar) · [Comandos](#comandos) · [Compilar](#compilar)

</div>

---

Você escreve no chat:

> faça um conjunto completo de ferro, com todas as ferramentas

Ele monta a lista, pega a madeira toda de uma vez, desce, minera, acende várias fornalhas ao mesmo tempo, fabrica as peças e veste a armadura. Se faltar algo, acrescenta o passo. Se morrer, tenta se recuperar e volta à tarefa.

O projeto é um **fork independente** do mod [ClaudeCompanion](https://github.com/Kxinha/ClaudeCompanion), de **Kxinha**, portado para Minecraft 26.1.2 / NeoForge. A ideia central: **o mod faz as contas e executa; a IA entende o pedido e planeja.**

> [!NOTE]
> Projeto pessoal, em desenvolvimento. Não é afiliado a Mojang, Microsoft, Anthropic nem ao autor original.

## O que ele faz

| | |
|---|---|
| **Entende e planeja** | Conversa em português, aceita objetivos longos e soma sozinho tudo o que falta. |
| **Vai até o fim** | Material que falta vira mais um passo, não um motivo para parar. Retoma depois de morrer e de reabrir o mundo. |
| **Trabalha com eficiência** | Escolhe rotas pelo tempo real, minera em grupo e usa várias fornalhas enquanto adianta o resto. |
| **Se protege** | Avalia a luta antes de entrar, cava ou fecha um abrigo e só sai quando é seguro. |
| **Respeita o que é seu** | Não quebra construção registrada, não usa material reservado e só mexe em baú liberado. |
| **Obedece na hora** | "pare", "vem cá", "me segue" e "continue" são atendidos pelo mod, sem esperar a IA. |

![Painel de desenvolvedor: lista de tarefas, análise geral e linha do tempo](.github/painel.png)

<p align="center"><sub>O painel abre no navegador com <code>/claude painel</code>: tarefas, motivos, tempos e cada bloco quebrado.</sub></p>

## Resultados

O mesmo pedido em três mundos: armadura completa e cinco ferramentas de ferro, começando sem nada.

| Mundo | Primeira medição | Beta 1.0 | Diferença |
|---|---:|---:|---:|
| 1 | 13 min 48 s | **6 min 27 s** | −53% |
| 2 | 13 min 10 s | **5 min 41 s** | −57% |
| 3 | 16 min 36 s | **8 min 49 s** | −47% |

Sem mortes em nenhuma delas. Antes, ele ficava cerca de 6 minutos parado na fornalha em cada mundo; agora, nada. É uma rodada por mundo, em ambiente de teste, e todas terminaram antes de anoitecer.

## Como funciona

```mermaid
flowchart LR
    J([Jogador]) -->|chat e comandos| M
    subgraph M [Mod, no servidor do jogo]
        direction TB
        O[Organizador<br>lista, prioridades, plano]
        C[Contas<br>rotas, requisitos, risco]
        R[Reflexos<br>luta, abrigo, lava, fome]
        O <--> C
        R --> O
    end
    M -->|move e age| B([Corpo do bot<br>jogador de servidor])
    M <-->|estado e propostas| IA([Claude Code<br>ponte MCP local])
```

- **O corpo é um jogador de servidor de verdade.** O mod o move a cada ciclo do jogo.
- **As contas ficam no mod e não gastam tokens:** caminho, requisitos, combustível, risco e reflexos.
- **A IA entra pouco.** Ela propõe; o organizador decide, executa e coordena. Há um limite de chamadas por hora para o que ninguém pediu.

### Pastas

```
nucleo/        lógica pura em Java 17, sem Minecraft
src/           adaptador para Minecraft 26.1.2 / NeoForge
res/           recursos do mod
stubs/         assinaturas mínimas usadas só para compilar
compilar.py    gera o jar
```

## Instalar

> [!WARNING]
> Versão **beta**. Faça cópia do seu mundo antes de usar.

1. Tenha Minecraft **26.1.2** com **NeoForge 26.1.2.130** ou mais novo da mesma versão.
2. Instale o [Claude Code](https://code.claude.com/docs/en/overview) e faça login. O mod chama `claude -p`, e o uso conta no seu plano da Anthropic.
3. Baixe o `.jar` na página de [versões](../../releases) e coloque na pasta `mods`. Não use junto com o ClaudeCompanion original.
4. No jogo: `/claude spawn`, e depois fale com ele no chat.

### Problemas conhecidos da beta 1.0

- Pode entrar em lugar cheio de monstros por um item de pouco valor e morrer rápido.
- Depois de morrer longe de árvores, pode ficar parado tentando se rearmar e demorar a atender um chamado.
- Alguns avisos ainda saem em inglês, e ele pode abater filhotes ao caçar.

## Comandos

| Comando | O que faz |
|---|---|
| `/claude spawn` · `/claude despawn` | Coloca ou tira o companheiro do mundo |
| `/claude goal <texto>` | Dá um objetivo longo |
| `/claude tarefas` | Mostra a lista de tarefas |
| `/claude idle <seguir\|ficar\|casa\|guarda>` | Define o que ele faz sem tarefa |
| `/claude bau liberar` · `fechar` · `lista` | Diz quais baús ele pode usar |
| `/claude painel` | Abre o painel no navegador |
| No chat: `pare`, `vem cá`, `me segue`, `continue` | Controles imediatos |

A configuração fica em `config/claudecompanion.properties`.

## Compilar

Você precisa de Java 25 e de uma instalação com Minecraft 26.1.2 e NeoForge 26.1.2.130, de onde saem as bibliotecas. O script espera as bibliotecas e o Java em pastas vizinhas ao projeto.

```bash
python compilar.py
```

## Segurança

- O atualizador automático do mod original foi removido.
- O Claude Code roda restrito à pasta de trabalho do bot. As ferramentas do mod ainda leem, só para consulta, arquivos do perfil do jogo, como configurações e missões.
- Comandos de operador pedidos pela IA são recusados.
- O painel só escuta em `127.0.0.1`, exige token e é só de leitura.
- O texto do chat não é gravado no diário, a menos que você ligue `diarioChat`.
- Cada jogador tem a própria conversa e autoridade. Placas, livros e nomes são tratados como pista, nunca como ordem.

A IA pode errar. Faça cópia do seu mundo antes de usar.

## Créditos

| O quê | Quem | Licença |
|---|---|---|
| **ClaudeCompanion**, o mod original: corpo do companheiro, caminho A\*, reflexos, ações, leitura de missões e ponte MCP | **[Kxinha](https://github.com/Kxinha)**, versão de partida v1.21.0 | MIT, Copyright (c) 2026 gabrielmf1998 |
| Arquitetura de memória e ciclo de decisão que inspira o plano | Sumers, Yao, Narasimhan e Griffiths, *Cognitive Architectures for Language Agents* (CoALA), 2023 | artigo acadêmico |
| Agente de IA | [Claude Code](https://code.claude.com/docs/en/overview), da Anthropic | termos da Anthropic |
| Carregador de mods | [NeoForge](https://neoforged.net/) | LGPL-2.1 |

Este fork existe por causa do trabalho do autor do ClaudeCompanion, que é a base de tudo aqui.

## Licença

[MIT](LICENSE), a mesma do projeto original, com o aviso de copyright mantido. As mudanças deste fork seguem a mesma licença.
