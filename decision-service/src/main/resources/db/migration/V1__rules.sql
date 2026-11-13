-- Regras versionadas (design.md §4). Nada aqui é editado no lugar: editar = nova versão.

CREATE TABLE rules (
  id          text        NOT NULL,
  version     int         NOT NULL,
  definition  jsonb       NOT NULL,       -- o JSON validado pelo RuleParser, já com "version"
  created_by  text        NOT NULL,
  created_at  timestamptz NOT NULL DEFAULT now(),
  PRIMARY KEY (id, version)
);

-- snapshot imutável: o que o motor carrega; rollback = reativar um snapshot anterior
CREATE TABLE rule_sets (
  version     bigserial   PRIMARY KEY,
  snapshot    jsonb       NOT NULL,       -- {version, thresholds, rules: [definições completas]}
  rule_refs   jsonb       NOT NULL,       -- [{id, version}], para listar sem abrir o snapshot
  status      text        NOT NULL DEFAULT 'DRAFT'
              CHECK (status IN ('DRAFT', 'ACTIVE', 'SHADOW', 'RETIRED')),
  created_by  text        NOT NULL,
  created_at  timestamptz NOT NULL DEFAULT now()
);

-- no máximo um ACTIVE e um SHADOW, garantido pelo banco
CREATE UNIQUE INDEX rule_sets_one_active ON rule_sets (status) WHERE status IN ('ACTIVE', 'SHADOW');

CREATE TABLE rule_set_activations (
  id          bigserial   PRIMARY KEY,
  version     bigint      REFERENCES rule_sets (version),
  action      text        NOT NULL CHECK (action IN ('ACTIVATE', 'SHADOW', 'SHADOW_OFF', 'ROLLBACK')),
  actor       text        NOT NULL,
  at          timestamptz NOT NULL DEFAULT now()
);
