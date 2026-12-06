# Plano — separar roles de migração e de runtime no Neon

**Status: PLANO, NADA FOI APLICADO.** Este documento é o material de revisão do dono:
o SQL aqui NÃO foi executado em produção nem em branch, e nenhum código/config mudou.
Tudo que toca produção está marcado com ⚠️ e exige confirmação explícita do dono antes
de rodar (regra do AGENTS.md: sem `DROP`/`ALTER` em produção sem confirmação; migracoes
sempre ensaiadas primeiro numa branch do Neon). Sem segredos nem hosts neste documento.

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

### 3.2 Transferir a propriedade dos objetos ⚠️

Gerar e executar um `ALTER ... OWNER TO` por objeto (explícito e revisável):

```sql
-- Gera os comandos; conferir a lista antes de executar
SELECT format('ALTER TABLE public.%I OWNER TO campeao_migrador;', tablename)
FROM pg_tables WHERE schemaname = 'public' AND tableowner = 'campeao_app';

SELECT format('ALTER SEQUENCE public.%I OWNER TO campeao_migrador;', sequencename)
FROM pg_sequences WHERE schemaname = 'public' AND sequenceowner = 'campeao_app';
```

Inclui necessariamente `flyway_schema_history` (é uma tabela como as outras). A tabela
`favorites` referência `users` por FK — trocar o dono não mexe nas constraints, mas o
ensaio (seção 5) é quem confirma.

### 3.3 GRANTs de runtime ⚠️

```sql
GRANT SELECT, INSERT, UPDATE, DELETE ON ALL TABLES IN SCHEMA public TO campeao_app;
GRANT USAGE, SELECT ON ALL SEQUENCES IN SCHEMA public TO campeao_app;
```

Nota: o `GRANT ... ON ALL TABLES` inclui `flyway_schema_history` (a app recebe DML sobre
ela, mas nenhum código a toca). Se o dono preferir endurecer mais, excluir essa tabela
do grant é possível com grants por tabela — o ensaio não exige; ficou como opção.

### 3.4 Objetos FUTUROS criados pelo migrador ⚠️

Para a próxima migração (V4+) já nascer acessível à app sem novo grant manual:

```sql
ALTER DEFAULT PRIVILEGES FOR ROLE campeao_migrador IN SCHEMA public
  GRANT SELECT, INSERT, UPDATE, DELETE ON TABLES TO campeao_app;

ALTER DEFAULT PRIVILEGES FOR ROLE campeao_migrador IN SCHEMA public
  GRANT USAGE, SELECT ON SEQUENCES TO campeao_app;
```

### 3.5 Fechar o CREATE da app ⚠️

```sql
REVOKE CREATE ON SCHEMA public FROM campeao_app;
```

Se a role tiver o direito via memória de grupo (não é o caso hoje), conferir com
`\du`/`pg_auth_members` antes. Depois do revoke, repetir a checagem de 3.0:
`has_schema_privilege('campeao_app', 'public', 'CREATE')` deve dar `false`.

### 3.6 Verificações DEPOIS (leitura)

Repetir os quatro blocos de 3.0. Espera-se:

- `tableowner`/`sequenceowner` = `campeao_migrador` para todos os objetos;
- `role_table_grants` de `campeao_app` = só `SELECT/INSERT/UPDATE/DELETE` (sem nada de
  DDL — DDL nunca aparece em `role_table_grants`, a checagem de `CREATE` é a de schema);
- `has_schema_privilege('campeao_app', 'public', 'CREATE')` = `false`.

## 4. Mudança de código/config (DESCRITO, não implementado)

- **`backend/src/main/resources/application.yml`**: definir
  `spring.flyway.user: ${FLYWAY_USER}` e `spring.flyway.password: ${FLYWAY_PASSWORD}`
  (e `spring.flyway.url` só se um dia o migrador usar outra rota de conexão; hoje o
  default herda o datasource). O `spring.datasource.username/password` continua a
  `campeao_app` — é o runtime.
- **VM**: acrescentar `FLYWAY_USER` e `FLYWAY_PASSWORD` ao
  `/etc/campeao-favorito.env` (permissão 600), antes do deploy do jar novo.
- Em dev/test nada muda: sem as variáveis, o Flyway continua usando as credenciais do
  datasource (perfil local/CI tem uma role só).
- O jar ATUAL ignora `FLYWAY_*`; por isso a ordem de deploy da seção 6 é segura
  (variáveis podem entrar na VM antes do jar).

## 5. Ensaio obrigatório — branch do Neon

⚠️ Criar branch a partir da produção com **auto-delete** (expiração configurada, ex.:
algumas horas). Conferir na branch se as roles existem (elas vêm do ponto de criação) e
redefinir senhas das roles se a branch não as trouxer — comportamento a confirmar na
hora, no console do Neon. Rodar o SQL da seção 3 INTEIRO na branch (sem tocar
produção) e depois:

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

## 6. Ordem de deploy em produção (SÓ com confirmação explícita do dono)

1. **Backup manual**: rodar `backup-neon.yml` (_Run workflow_) e confirmar verde + validar
   o artifact — é o ponto de restauração do rollback.
2. ⚠️ **SQL da seção 3 em produção** (3.1 → 3.6, com as verificações de leitura antes e
   depois). Entre 3.2 e 3.3 há uma janela curta em que a app é dona de nada — rodar os
   blocos em sequência, sem pausa longa, e a app continua funcionando (DML não depende de
   ser dono; o único `REVOKE` é o de `CREATE`, que a app não usa em runtime).
3. ⚠️ **Variáveis na VM antes do jar**: acrescentar `FLYWAY_USER`/`FLYWAY_PASSWORD` ao
   env do systemd. O jar atual ignora — sem efeito até o passo 4.
4. ⚠️ **Trocar o jar** (procedimento de `docs/auditoria-infra.md`/handoff: `app.jar.bak`
   conservado) e reiniciar o serviço.
5. **Validar**: cadastro + login (DML ok), health ok, e se houver migração nova no jar,
   `installed_by = campeao_migrador`.

## 7. Rollback (produção, ⚠️, só com o dono)

Inverter a propriedade e as variáveis:

1. Trocar o jar de volta (`app.jar.bak`) — o jar antigo não conhece `FLYWAY_*` e o
   Flyway volta a rodar como o usuário do datasource.
2. ⚠️ Reverter a propriedade ANTES de reiniciar (senão a próxima migração do jar antigo
   falha por falta de DDL):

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
