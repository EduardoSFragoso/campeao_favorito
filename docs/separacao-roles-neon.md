# Plano — separar roles de migração e de runtime no Neon

**Status: EXECUTADO EM PRODUÇÃO em 2026-12-09.** Ensaio na branch do Neon: todos os
critérios OK (seção 5). Execução em produção: backup manual verde antes, transação
aplicada, variáveis trocadas, serviço reiniciado sem jar novo, API 200 e
login/favoritos validados (registro completo na seção 6). O ensaio e a execução
confirmaram os pré-requisitos de role documentados em 3.2. Nenhum segredo nem host
neste documento.

## 1. Estado ANTES (até 2026-12-09)

- `campeao_app` é **dona das tabelas** do schema `public` (CRUD + `CREATE` no schema, o
  que o Flyway precisa) e é a role usada pela aplicação **E** pelo Flyway no boot.
- `campeao_backup` é só leitura (`pg_read_all_data`), usada pelo backup diário
  (`backup-neon.yml`).
- Conexão pelo host `-pooler` com `sslmode=require` (sem `channel_binding` — o JDBC não
  usa). O env da VM (`/etc/campeao-favorito.env`, permissão 600) guarda as credenciais.

Problema: a role de runtime poder DDL (`CREATE` no schema) amplia o estrago de um
vazamento da senha da app — um invasor poderia criar/alterar estruturas, não só dados.

## 2. Alvo — APLICADO em 2026-12-09

| Role | Uso | Privilégios |
|---|---|---|
| `campeao_migrador` (criada em 2026-12-09) | SÓ o Flyway, nunca a aplicação | Dona das tabelas, sequências e `flyway_schema_history` (DDL) |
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

## 6. Ordem de deploy em produção — EXECUTADA em 2026-12-09 ✅

**EXECUTADA e validada pelo dono em 2026-12-09, nesta ordem e sem intercorrências:**

1. **Backup manual**: `backup-neon.yml` rodado manualmente e confirmado verde + artifact
   validado ANTES de qualquer alteração.
2. **SQL da seção 3**: role `campeao_migrador` criada com senha forte (só no env da VM);
   grants de pré-requisito; transação única de 3.2 aplicada com sucesso (app em
   execução); pertencimentos temporários (`TO CURRENT_USER`) revogados após o `COMMIT`;
   verificações de leitura confirmaram dono de TODAS as tabelas/sequências =
   `campeao_migrador` (3.6 conforme esperado).
3. **Variáveis na VM DEPOIS do `COMMIT`, sem reiniciar o app entre as etapas**:
   `FLYWAY_USER`/`FLYWAY_PASSWORD` trocados para o migrador.
4. **Reinício do serviço** (`systemctl restart`) — sem jar novo (o jar do PR 103 já lia
   as variáveis; `app.jar.bak` segue como rollback do jar).
5. **Validação**: API 200 e login/favoritos validados.

Limpeza pós-execução: backup do arquivo de ambiente apagado e branch de ensaio do Neon
(com auto-delete) apagada.

## 7. Rollback (produção, ⚠️, só com o dono)

**Rollback real da separação de roles** (sem envolver jar — o jar atual não precisa
voltar; `app.jar.bak` segue como rollback SEPARADO, só se o próprio jar precisar regredir):

1. ⚠️ **Devolver o dono**: `ALTER ... OWNER TO campeao_app` nas tabelas e sequências
   (mesmos pré-requisitos de role de 3.2: os `GRANT ... TO CURRENT_USER` antes, os
   `REVOKE` depois) + `GRANT CREATE ON SCHEMA public TO campeao_app;`.
2. ⚠️ **Devolver as variáveis**: `FLYWAY_USER`/`FLYWAY_PASSWORD` de volta para
   `campeao_app` (mesmos valores de `DB_USER`/`DB_PASSWORD`) no env da VM.
3. **NESSA ORDEM (1 → 2), SEM reiniciar o serviço entre as etapas** — um boot com
   `FLYWAY_*` do migrador contra um banco que voltou a ser do `campeao_app` falha, e um
   boot com `FLYWAY_*` da app contra um banco ainda do migrador não aplica DDL. O
   systemd só lê as variáveis no restart, que é o passo final (e só se for preciso —
   o processo em execução não é afetado por nenhuma das duas etapas).
4. **Catastrófico** (dados corrompidos): restaurar o banco do backup manual (o mais
   recente verde do `backup-neon.yml`) — a alteração de roles NÃO é motivo de restore
   por si só; nunca `DROP` por conta própria.
5. Registrar no `handoff.md` o que foi feito e o resultado.
