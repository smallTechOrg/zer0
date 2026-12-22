-- SMA-191 Phase 7: runtime model choice (spec/architecture.md › "Slack teammate (SMA-191)", spec/agent.md ›
-- "Decided: runtime model choice").

-- Settings changed at runtime on /admin/models. A missing key means the built-in default:
--   model.default                 the model for everything (default: ZER0_LLM_MODEL, else claude-haiku-5-5)
--   model.reasoning               the model a session switches to after model.escalate_after_rounds tool rounds
--                                 (default claude-sonnet-5-5; 'none' = never switch)
--   model.escalate_after_rounds   tool rounds before the switch (default 2)
--   price.<model>.in / .out       USD per million input / output tokens
-- updated_by: zer0:<user id> of the person who changed it on the admin page.
CREATE TABLE app_setting (
    key        TEXT PRIMARY KEY,
    value      TEXT        NOT NULL,
    updated_by TEXT,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now()
);
