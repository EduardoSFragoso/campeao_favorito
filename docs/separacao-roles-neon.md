# Plano — separar roles de migração e de runtime no Neon

**Status: ensaio CONCLUÍDO na branch do Neon (todos os critérios OK — seção 5); produção
NÃO foi tocada.** O SQL foi executado e validado na branch de ensaio (com auto-delete);
a execução em produção está pendente da confirmação explícita do dono (seção 6). O
config do Flyway próprio (PR 103) JÁ ESTÁ EM PRODUÇÃO — jar publicado em 2026-12-09,
com `FLYWAY_USER`/`FLYWAY_PASSWORD` na VM iguais a `DB_USER`/`DB_PASSWORD` (comportamento
idêntico ao de antes). Nenhum segredo nem host neste documento.

## 1. Estado atual

- `campeao_app` é **dona das tabelas** do schema `public` (CRUD + `CREATE` no schema, o
  que o Flyway precisa) e é a role usada pela aplicação **E** pelo Flyway no boot.
- `campeao_backup` é só leitura (`pg_read_all_data`), usada pelo backup diário
  (`backup-neon.yml`).
- Conexão pelo host `-pooler` com `sslmode=require` (sem `channel_binding` — o JDBC não
  usa). O env da VM (`/etc/campeao-favorito.env`, permissão 600) guarda as credenciais.

Problema: a role de runtime poder DDL (`CREATE` no schema) amplia o estrago de um
vazamento da senha da app — um invasor poderia criar/alterar estruturas, não só dados.

## 2. Alvo

| Role | Uso | Privilégios |
|---|---|---|
| `campeao_migrador` (NOVA) | SÓ o Flyway, nunca a aplicação | Dona das tabelas, sequências e `flyway_schema_history` (DDL) |
| `campeao_app` | Aplicação em runtime | `SELECT/INSERT/UPDATE/DELETE` nas tabelas + `USAGE/SELECT` nas sequências; **sem** `CREATE` no schema `public`, **sem** DDL |
| `campeao_backup` | Backup diário | (inalterado) só leitura, `pg_read_all_data` |

## 3. SQL de revisão (ordem de execução)

Rodar como a role dona do banco (a `neondb_owner` NUNCA vai para o runtime). Cada bloco
⚠️ só em produção, com confirmação do dono; o ensaio (seção 5) roda o mesmo SQL na
branch primeiro.

### 3.0 Verificações ANTES (leitura, sem risco)

Confirmar o que `campeao_app` possui e o que ela consegue hoje:

```sql
-- Quem é dono do quê no schema public (tabelas incluem flyway_schema_history)
SELECT tablename, tableowner FROM pg_tables
WHERE schemaname = 'public' ORDER BY tablename;

-- Sequências e dono
SELECT sequencename, sequenceowner FROM pg_sequences
WHERE schemaname = 'public' ORDER BY sequencename;

-- Grants vigentes de campeao_app
SELECT grantee, table_name, privilege_type
FROM information_schema.role_table_grants
WHERE grantee = 'campeao_app' AND table_schema = 'public'
ORDER BY table_name, privilege_type;

-- campeao_app consegue CREATE no schema public hoje?
SELECT has_schema_privilege('campeao_app', 'public', 'CREATE');
```

Espera-se: dono de tudo = `campeao_app`; `has_schema_privilege(..., 'CREATE')` = `true`.

### 3.1 Criar a role ⚠️

```sql
CREATE ROLE campeao_migrador LOGIN PASSWORD '<SENHA_FORTE_NO_ENV_DA_VM>';
```

- Gerar senha forte fora do repositório; guardar direto no
  `/etc/campeao-favorito.env` da VM (nomes sugeridos: `FLYWAY_USER`, `FLYWAY_PASSWORD`).
- Nunca colar a senha em log, chat ou ticket.

### 3.2 Propriedade, grants e CREATE numa ÚNICA transação ⚠️

⚠️ Os passos (a)–(d), detalhados em 3.3–3.5, rodam em UMA transação só (`BEGIN` …
`COMMIT`). Motivo: o `OWNER TO` tira de `campeao_app` as permissões IMPLÍCITAS de dono
no mesmo instante — fora de transação, entre o `ALTER` e os `GRANT` seguintes haveria
uma janela REAL de `permission denied` para a aplicação em produção. Dentro da
transação, as outras sessões (incluída a app) seguem vendo o estado de antes até o
`COMMIT`; se qualquer passo falhar, nada é aplicado.

Prévia (fora da transação, só para conferir a lista de objetos que serão tocados):

```sql
SELECT format('ALTER TABLE public.%I OWNER TO campeao_migrador;', tablename)
FROM pg_tables WHERE schemaname = 'public' AND tableowner = 'campeao_app';

SELECT format('ALTER SEQUENCE public.%I OWNER TO campeao_migrador;', sequencename)
FROM pg_sequences WHERE schemaname = 'public' AND sequenceowner = 'campeao_app';
```

Pré-requisitos do executor — o ensaio na branch do Neon PROVOU que, sem eles, o
`ALTER OWNER` falha: sem `CREATE` no schema, o erro é `permission denied for schema
public`; sem poder assumir as duas roles (`SET ROLE`), o erro é `must be owner of
table flyway_schema_history`. Rodar ANTES da transação:

```sql
GRANT USAGE, CREATE ON SCHEMA public TO campeao_migrador;
GRANT campeao_app TO CURRENT_USER WITH INHERIT TRUE, SET TRUE;
GRANT campeao_migrador TO CURRENT_USER WITH INHERIT TRUE, SET TRUE;
```

(`CURRENT_USER` é a role executora no console do Neon — a dona do banco.)

A transação em si (copiar inteira; inclui necessariamente `flyway_schema_history`,
que é uma tabela como as outras):

```sql
BEGIN;

-- (a) propriedade de tabelas e sequências → campeao_migrador
DO $$
DECLARE r record;
BEGIN
  FOR r IN SELECT tablename FROM pg_tables
           WHERE schemaname = 'public' AND tableowner = 'campeao_app'
  LOOP
    EXECUTE format('ALTER TABLE public.%I OWNER TO campeao_migrador', r.tablename);
  END LOOP;
  FOR r IN SELECT sequencename FROM pg_sequences
           WHERE schemaname = 'public' AND sequenceowner = 'campeao_app'
  LOOP
    EXECUTE format('ALTER SEQUENCE public.%I OWNER TO campeao_migrador',
                   r.sequencename);
  END LOOP;
END
$$;

-- (b) grants de runtime (DML) + fechar o histórico do Flyway
GRANT SELECT, INSERT, UPDATE, DELETE ON ALL TABLES IN SCHEMA public TO campeao_app;
GRANT USAGE, SELECT ON ALL SEQUENCES IN SCHEMA public TO campeao_app;
-- a app não usa o histórico do Flyway: revogar o DML que o grant acima lhe deu
REVOKE ALL ON public.flyway_schema_history FROM campeao_app;

-- (c) objetos FUTUROS criados pelo migrador já nascem acessíveis à app
ALTER DEFAULT PRIVILEGES FOR ROLE campeao_migrador IN SCHEMA public
  GRANT SELECT, INSERT, UPDATE, DELETE ON TABLES TO campeao_app;

ALTER DEFAULT PRIVILEGES FOR ROLE campeao_migrador IN SCHEMA public
  GRANT USAGE, SELECT ON SEQUENCES TO campeao_app;

-- (d) fechar o CREATE da app
REVOKE CREATE ON SCHEMA public FROM campeao_app;

COMMIT;

-- DEPOIS do COMMIT: desfazer os memberships temporários do executor
REVOKE campeao_app FROM CURRENT_USER;
REVOKE campeao_migrador FROM CURRENT_USER;
```

A tabela `favorites` referência `users` por FK — trocar o dono não mexe nas
constraints, mas o ensaio (seção 5) é quem confirma.

### 3.3 Detalhe do passo (b): grants de runtime e o histórico do Flyway

O `GRANT ... ON ALL TABLES` daria DML à app até sobre `flyway_schema_history`; como a
aplicação nunca toca no histórico (só o Flyway, via `campeao_migrador`), o passo (b)
termina com `REVOKE ALL ON public.flyway_schema_history FROM campeao_app;` — o
histórico fica acessível apenas ao dono (`campeao_migrador`).

### 3.4 Detalhe do passo (c): objetos futuros

Os `ALTER DEFAULT PRIVILEGES FOR ROLE campeao_migrador` fazem as tabelas e sequências
que as próximas migrações (V4+) criarem já nascerem acessíveis à app, sem grant manual
a cada migração.

### 3.5 Detalhe do passo (d): fechar o CREATE da app

O `REVOKE CREATE ON SCHEMA public FROM campeao_app;` encerra o DDL da role de runtime.
Se a role tiver o direito via memória de grupo (não é o caso hoje), conferir com
`\du`/`pg_auth_members` antes. Depois do `COMMIT`, repetir a checagem de 3.0:
`has_schema_privilege('campeao_app', 'public', 'CREATE')` deve dar `false`.

### 3.6 Verificações DEPOIS (leitura)

Repetir os quatro blocos de 3.0. Espera-se:

- `tableowner`/`sequenceowner` = `campeao_migrador` para todos os objetos;
- `role_table_grants` de `campeao_app` = só `SELECT/INSERT/UPDATE/DELETE` nas tabelas de
  dados, e `flyway_schema_history` NÃO aparece (o `REVOKE ALL` do passo (b) a tirou);
- `has_schema_privilege('campeao_app', 'public', 'CREATE')` = `false`.

## 4. Mudança de código/config (implementada no PR 103 e EM PRODUÇÃO desde 2026-12-09)

- **`backend/src/main/resources/application-prod.yml`** (SÓ no perfil prod): definir
  `spring.flyway.user: ${FLYWAY_USER}`, `spring.flyway.password: ${FLYWAY_PASSWORD}` e
  `spring.flyway.url: ${DB_URL}` (sem default em nenhuma). O
  `spring.datasource.username/password` continua a `campeao_app` — é o runtime.
- **Por que NÃO no `application.yml`**: se a propriedade existir no YAML de todos os
  perfis, o valor precisa de um default (`${FLYWAY_USER:}` para não quebrar o boot em
  dev/CI) — e aí, em dev/CI, o Spring Boot lê `spring.flyway.user` PRESENTE (ainda que
  vazio) e cria um **datasource dedicado para o Flyway** em vez de herdar o datasource
  da app, com url vazia: o Flyway quebra em dev/CI. No perfil prod isso não acontece
  porque lá as variáveis SEMPRE estarão definidas no env da VM.
- **VM**: acrescentar `FLYWAY_USER` e `FLYWAY_PASSWORD` ao
  `/etc/campeao-favorito.env` (permissão 600), antes do deploy do jar novo.
- Em dev/test nada muda: sem a propriedade em `application.yml`, o Flyway continua
  usando as credenciais do datasource (perfil local/CI tem uma role só).
- O jar ATUAL ignora `FLYWAY_*`; por isso a ordem de deploy da seção 6 é segura
  (variáveis podem entrar na VM antes do jar).

## 5. Ensaio obrigatório — branch do Neon

⚠️ Criar branch a partir da produção com **auto-delete** (expiração configurada, ex.:
algumas horas). Conferir na branch se as roles existem (elas vêm do ponto de criação) e
redefinir senhas das roles se a branch não as trouxer — comportamento a confirmar na
hora, no console do Neon. Rodar o SQL da seção 3 INTEIRO na branch (sem tocar
produção) e depois:

**Risco PROVADO no ensaio e já incorporado ao script de 3.2.** Sem os grants de
pré-requisito, o `ALTER ... OWNER TO` falha por pertencimento de role (`must be able to
set role for object` / `must be owner of table flyway_schema_history`) ou por falta de
`CREATE` no schema (`permission denied for schema public`). A saída é o que está em
3.2: os `GRANT ... TO CURRENT_USER WITH INHERIT TRUE, SET TRUE` ANTES da transação e os
`REVOKE ... FROM CURRENT_USER` DEPOIS do `COMMIT`. Se o `OWNER TO` falhar por outra
razão, NÃO improvisar: registrar o erro no `handoff.md` e reavaliar o plano.

1. Subir a aplicação **contra a branch** apontando `DATABASE_URL` para ela, com
   datasource `campeao_app` e `FLYWAY_USER=campeao_migrador` → a app sobe e o health
   responde.
2. **Migração futura com o migrador**: criar uma migração descartável `V4` (ex.: um
   `COMMENT` ou criação e drop de tabela inofensiva), subir o jar → o Flyway aplica como
   `campeao_migrador` (conferir em `flyway_schema_history.installed_by`). Apagar a V4
   depois do ensaio.
3. **A app NÃO consegue DDL**: conectado como `campeao_app` (psql ou sessão SQL do
   console), `CREATE TABLE ensaio_ddl (id int);` deve FALHAR com
   `permission denied for schema public`. Confirmar também que o DML continua ok
   (`INSERT`/`SELECT` de uma linha de teste — usar conta fictícia e apagar).
4. **`CorridaBancoRealTest` passa** contra a branch (é o teste que já existe para
   corrida de banco real).

**Critérios de sucesso — TODOS obrigatórios**: (1) app sobe; (2) migração aplica com
`installed_by = campeao_migrador`; (3) `CREATE TABLE` como `campeao_app` falha; (4)
`CorridaBancoRealTest` verde. Qualquer falha: NÃO seguir para produção; registrar o
resultado no `handoff.md` e reavaliar o plano.

**Resultado do ensaio (branch do Neon, com auto-delete) — TODOS os critérios OK:**

- a transação de 3.2 aplicou sem erro COM os grants de pré-requisito (e a verificação
  de 3.6 conferiu exatamente como esperado: dono = `campeao_migrador`, grants de DML
  sem o histórico, `CREATE` fechado para a app);
- o migrador criou uma tabela de teste e a app a acessou — os `ALTER DEFAULT
  PRIVILEGES` funcionam para objetos futuros;
- a app NÃO conseguiu criar tabela (`permission denied for schema public`);
- a app subiu e o Flyway validou/aplicou com o migrador.

## 6. Ordem de deploy em produção (SÓ com confirmação explícita do dono)

**PENDENTE da confirmação explícita do dono — nada foi aplicado em produção.** O ensaio
na branch do Neon está concluído (seção 5); os passos abaixo são a ordem validada.

1. **Backup manual**: rodar `backup-neon.yml` (_Run workflow_) e confirmar verde + validar
   o artifact — é o ponto de restauração do rollback.
2. ⚠️ **SQL da seção 3 em produção** (3.1, depois os grants de pré-requisito e a
   transação única de 3.2, com as verificações de leitura antes e depois) — **com o app
   EM EXECUÇÃO** (não precisa parar nada): a transação é atômica e as outras sessões
   seguem vendo o estado de antes até o `COMMIT` (o `OWNER TO` tira de `campeao_app` as
   permissões implícitas de dono no mesmo instante — FORA de transação haveria janela
   REAL de `permission denied`). Os `REVOKE` dos memberships do executor vêm logo após
   o `COMMIT`.
3. ⚠️ **Variáveis `FLYWAY_USER`/`FLYWAY_PASSWORD` na VM SÓ DEPOIS do `COMMIT` — e SEM
   reiniciar o app entre as duas etapas.** Trocar o env do systemd para o migrador
   imediatamente após o `COMMIT` (a troca no arquivo não afeta o processo em execução —
   o systemd relê no restart). Motivo: um boot do Flyway com `campeao_app` DEPOIS da
   separação FALHARIA (a role perdeu o `CREATE` e o acesso ao histórico) — se o serviço
   reiniciar com o jar atual nesse intervalo, o boot morre. A janela é curta, mas existe:
   não reiniciar o serviço entre o `COMMIT` e o passo 4.
4. ⚠️ **Reiniciar o serviço** (`systemctl restart campeao-favorito`) para ler as
   variáveis novas do migrador — **nenhum jar novo é necessário**: o jar em produção já
   é o do PR 103 (publicado 2026-12-09, com `FLYWAY_USER`/`FLYWAY_PASSWORD` na VM
   iguais a `DB_USER`/`DB_PASSWORD`, comportamento idêntico ao de antes da separação).
   O `app.jar.bak` segue como rollback do jar.
5. **Validar**: cadastro + login (DML ok), health ok, e se houver migração nova no jar,
   `installed_by = campeao_migrador`.

## 7. Rollback (produção, ⚠️, só com o dono)

Inverter a propriedade e as variáveis:

1. Trocar o jar de volta (`app.jar.bak`) — o jar antigo não conhece `FLYWAY_*` e o
   Flyway volta a rodar como o usuário do datasource.
2. ⚠️ Reverter a propriedade ANTES de reiniciar (senão a próxima migração do jar antigo
   falha por falta de DDL). Os mesmos pré-requisitos de role provados no ensaio valem
   aqui — os `GRANT ... TO CURRENT_USER` de 3.2 antes, `REVOKE` depois:

   ```sql
   SELECT format('ALTER TABLE public.%I OWNER TO campeao_app;', tablename)
   FROM pg_tables WHERE schemaname = 'public' AND tableowner = 'campeao_migrador';
   SELECT format('ALTER SEQUENCE public.%I OWNER TO campeao_app;', sequencename)
   FROM pg_sequences WHERE schemaname = 'public' AND sequenceowner = 'campeao_migrador';
   GRANT CREATE ON SCHEMA public TO campeao_app;
   -- (opcional) DROP ROLE se nada mais depender: só depois de revogar grants e
   -- reatribuir propriedade; conferir pg_auth_members antes
   ```

3. Remover `FLYWAY_USER`/`FLYWAY_PASSWORD` do env da VM (ou deixar — o jar antigo
   ignora; remover por higiene).
4. **Catastrofico** (dados corrompidos): restaurar o banco do backup do passo 1 da
   seção 6 — a alteração de roles NÃO é motivo de restore por si só; nunca `DROP` por
   conta própria.
5. Registrar no `handoff.md` o que foi feito e o resultado.
