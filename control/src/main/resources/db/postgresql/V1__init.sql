-- PostgreSQL 15. Each row gets the 48-bit Unix millisecond timestamp, version 7,
-- and the RFC variant plus 74 random bits from the tail of gen_random_uuid().
CREATE FUNCTION gateway_uuid_v7() RETURNS uuid
LANGUAGE sql VOLATILE AS $$
    SELECT (lpad(to_hex(floor(extract(epoch FROM clock_timestamp()) * 1000)::bigint), 12, '0')
            || '7' || right(replace(gen_random_uuid()::text, '-', ''), 19))::uuid
$$;

-- Tables, sequences and column descriptions

CREATE TABLE account_affinity (
    key_id uuid NOT NULL,
    model character varying(256) NOT NULL,
    api character varying(40) NOT NULL,
    business_id character varying(128) DEFAULT ''::character varying NOT NULL,
    endpoint text NOT NULL,
    revision bigint NOT NULL,
    confirmed_at timestamp with time zone DEFAULT statement_timestamp() NOT NULL,
    create_time timestamp with time zone DEFAULT statement_timestamp() NOT NULL,
    last_update_time timestamp with time zone DEFAULT statement_timestamp() NOT NULL,
    deleted boolean DEFAULT false NOT NULL
);

CREATE TABLE account_api_key (
    id uuid NOT NULL,
    digest character(64) NOT NULL,
    name character varying(120) NOT NULL,
    diagnostic boolean DEFAULT false NOT NULL,
    playground boolean DEFAULT false NOT NULL,
    last_request_at timestamptz DEFAULT 'epoch' NOT NULL,
    user_id uuid NOT NULL,
    team_id uuid NOT NULL,
    retry_enabled boolean DEFAULT false NOT NULL,
    affinity_enabled boolean DEFAULT false NOT NULL,
    allow_protocol_conversion boolean DEFAULT false NOT NULL,
    revision bigint DEFAULT 1 NOT NULL,
    key_prefix text DEFAULT ''::text NOT NULL,
    expires_at timestamp with time zone DEFAULT 'infinity'::timestamp with time zone NOT NULL,
    allowed_models text[] DEFAULT '{}'::text[] NOT NULL,
    tpm_limit bigint DEFAULT '-1'::integer NOT NULL,
    allowed_ips text[] DEFAULT '{}'::text[] NOT NULL,
    rpm_limit integer DEFAULT '-1'::integer NOT NULL,
    budget_period text DEFAULT 'monthly'::text NOT NULL,
    budget_limit numeric DEFAULT '-1'::integer NOT NULL,
    budget_currency character varying(3) DEFAULT 'CNY'::character varying NOT NULL,
    create_time timestamp with time zone DEFAULT statement_timestamp() NOT NULL,
    last_update_time timestamp with time zone DEFAULT statement_timestamp() NOT NULL,
    deleted boolean DEFAULT false NOT NULL,
    CONSTRAINT account_api_key_budget_limit_check CHECK (((budget_limit = ('-1'::integer)::numeric) OR (budget_limit > (0)::numeric))),
    CONSTRAINT account_api_key_budget_period_check CHECK ((budget_period = ANY (ARRAY['daily'::text, 'monthly'::text]))),
    CONSTRAINT account_api_key_internal_kind_check CHECK (NOT (diagnostic AND playground)),
    CONSTRAINT account_api_key_check CHECK ((retry_enabled OR (NOT affinity_enabled))),
    CONSTRAINT account_api_key_id_check CHECK ((id <> '00000000-0000-0000-0000-000000000000'::uuid)),
    CONSTRAINT account_api_key_rpm_limit_check CHECK (((rpm_limit = '-1'::integer) OR (rpm_limit > 0))),
    CONSTRAINT account_api_key_tpm_limit_check CHECK (((tpm_limit = '-1'::integer) OR (tpm_limit > 0)))
);

CREATE TABLE customer_rate_token_window (
    rate_session jsonb DEFAULT '{}'::jsonb NOT NULL,
    request_id character varying(128) NOT NULL,
    admission_day date DEFAULT CURRENT_DATE NOT NULL,
    key_id uuid NOT NULL,
    estimated bigint NOT NULL,
    actual bigint DEFAULT '-1'::integer NOT NULL,
    create_time timestamp with time zone DEFAULT statement_timestamp() NOT NULL,
    last_update_time timestamp with time zone DEFAULT statement_timestamp() NOT NULL,
    deleted boolean DEFAULT false NOT NULL,
    CONSTRAINT customer_rate_token_window_actual_check CHECK ((actual >= '-1'::integer)),
    CONSTRAINT customer_rate_token_window_estimated_check CHECK ((estimated >= 0))
) PARTITION BY RANGE (admission_day);

COMMENT ON COLUMN customer_rate_token_window.actual IS '-1 表示实际用量未核销，限额按预估占用。0 表示实际用量为零。';


CREATE TABLE customer_rate_node (
    boot_id uuid NOT NULL,
    heartbeat_day date DEFAULT CURRENT_DATE NOT NULL,
    callback_url text DEFAULT '' NOT NULL,
    create_time timestamptz DEFAULT statement_timestamp() NOT NULL,
    last_update_time timestamptz DEFAULT statement_timestamp() NOT NULL,
    deleted boolean DEFAULT false NOT NULL,
    PRIMARY KEY (boot_id, heartbeat_day)
) PARTITION BY RANGE (heartbeat_day);

CREATE TABLE customer_rate_epoch (
    bucket bigint PRIMARY KEY,
    owners uuid[] NOT NULL,
    quotas jsonb DEFAULT '{}' NOT NULL,
    archived_calls jsonb DEFAULT '{}' NOT NULL,
    create_time timestamptz DEFAULT statement_timestamp() NOT NULL,
    last_update_time timestamptz DEFAULT statement_timestamp() NOT NULL,
    deleted boolean DEFAULT false NOT NULL
) PARTITION BY RANGE (bucket);

CREATE TABLE account_member (
    customer_rpm_limit bigint DEFAULT -1 NOT NULL CHECK (customer_rpm_limit = -1 OR customer_rpm_limit > 0),
    customer_tpm_limit bigint DEFAULT -1 NOT NULL CHECK (customer_tpm_limit = -1 OR customer_tpm_limit > 0),
    user_id uuid NOT NULL,
    team_id uuid NOT NULL,
    team_admin boolean DEFAULT false NOT NULL,
    portal_access boolean DEFAULT true NOT NULL,
    create_time timestamp with time zone DEFAULT statement_timestamp() NOT NULL,
    last_update_time timestamp with time zone DEFAULT statement_timestamp() NOT NULL,
    deleted boolean DEFAULT false NOT NULL
);

CREATE INDEX account_member_portal_team ON account_member(team_id,user_id) WHERE portal_access AND NOT deleted;

CREATE TABLE account_member_source (
    user_id uuid NOT NULL,
    team_id uuid NOT NULL,
    source_id varchar(128) NOT NULL CHECK (source_id <> ''),
    create_time timestamptz DEFAULT statement_timestamp() NOT NULL,
    last_update_time timestamptz DEFAULT statement_timestamp() NOT NULL,
    deleted boolean DEFAULT false NOT NULL,
    PRIMARY KEY (user_id, team_id, source_id)
);

CREATE TABLE account_session (
    digest character(64) NOT NULL,
    user_id uuid NOT NULL,
    expires_at timestamp with time zone NOT NULL,
    create_time timestamp with time zone DEFAULT statement_timestamp() NOT NULL,
    last_update_time timestamp with time zone DEFAULT statement_timestamp() NOT NULL,
    deleted boolean DEFAULT false NOT NULL,
    session_epoch bigint DEFAULT 1 NOT NULL
);

CREATE TABLE account_team (
    customer_rpm_limit bigint DEFAULT -1 NOT NULL CHECK (customer_rpm_limit = -1 OR customer_rpm_limit > 0),
    customer_tpm_limit bigint DEFAULT -1 NOT NULL CHECK (customer_tpm_limit = -1 OR customer_tpm_limit > 0),
    id uuid NOT NULL,
    name character varying(120) NOT NULL,
    parent_team_id uuid DEFAULT '00000000-0000-0000-0000-000000000000' NOT NULL,
    org_path text DEFAULT '/' NOT NULL,
    org_depth smallint DEFAULT 0 NOT NULL CHECK (org_depth BETWEEN 0 AND 16),
    cost_center varchar(120) DEFAULT '' NOT NULL,
    external_source_id varchar(128) DEFAULT '' NOT NULL,
    external_dept_id varchar(256) DEFAULT '' NOT NULL,
    CONSTRAINT account_team_external_pair CHECK ((external_source_id = '') = (external_dept_id = '')),
    CONSTRAINT account_team_parent_depth CHECK (parent_team_id <> id AND (org_depth = 0) = (parent_team_id = '00000000-0000-0000-0000-000000000000'::uuid)),
    CONSTRAINT account_team_path_length CHECK (left(org_path,1) = '/' AND right(org_path,1) = '/' AND length(org_path) = 1 + 37 * org_depth),
    credit_limit numeric DEFAULT '-1'::integer NOT NULL,
    credit_currency character varying(3) DEFAULT ''::character varying NOT NULL,
    billing_mode text DEFAULT 'PREPAID'::text NOT NULL,
    allow_protocol_conversion boolean DEFAULT false NOT NULL,
    pool_preferences jsonb DEFAULT '{}'::jsonb NOT NULL,
    create_time timestamp with time zone DEFAULT statement_timestamp() NOT NULL,
    last_update_time timestamp with time zone DEFAULT statement_timestamp() NOT NULL,
    deleted boolean DEFAULT false NOT NULL,
    granted_models text[] DEFAULT '{}'::text[] NOT NULL,
    prepaid_reserve_mode text DEFAULT 'inherit' NOT NULL CHECK (prepaid_reserve_mode IN ('inherit','strict')),
    expires_at timestamptz DEFAULT 'infinity' NOT NULL,
    CONSTRAINT account_team_billing_mode_check CHECK ((billing_mode = ANY (ARRAY['PREPAID'::text, 'POSTPAID'::text]))),
    CONSTRAINT account_team_check CHECK (((credit_limit = ('-1'::integer)::numeric) OR (length((credit_currency)::text) = 3))),
    CONSTRAINT account_team_credit_limit_check CHECK (((credit_limit = ('-1'::integer)::numeric) OR (credit_limit >= (0)::numeric))),
    CONSTRAINT account_team_id_check CHECK ((id <> '00000000-0000-0000-0000-000000000000'::uuid))
);

CREATE TABLE account_user (
    id uuid NOT NULL,
    login character varying(254) NOT NULL,
    password_hash text NOT NULL,
    status text DEFAULT 'active' NOT NULL CHECK (status IN ('active','disabled')),
    display_name varchar(120) DEFAULT '' NOT NULL,
    external_id varchar(256) DEFAULT '' NOT NULL,
    local_password_enabled boolean DEFAULT true NOT NULL,
    disabled_reason text DEFAULT '' NOT NULL,
    disabled_at timestamptz DEFAULT 'epoch' NOT NULL,
    email character varying(254) DEFAULT ''::character varying NOT NULL,
    phone character varying(16) DEFAULT ''::character varying NOT NULL,
    show_inference_logs boolean DEFAULT false NOT NULL,
    create_time timestamp with time zone DEFAULT statement_timestamp() NOT NULL,
    last_update_time timestamp with time zone DEFAULT statement_timestamp() NOT NULL,
    deleted boolean DEFAULT false NOT NULL,
    session_epoch bigint DEFAULT 1 NOT NULL,
    CONSTRAINT account_user_id_check CHECK ((id <> '00000000-0000-0000-0000-000000000000'::uuid))
);

CREATE TABLE external_identity_provider (
    id varchar(128) PRIMARY KEY CHECK (id <> ''),
    name varchar(120) NOT NULL,
    kind varchar(16) NOT NULL CHECK (kind IN ('oidc','oauth2','ldap')),
    preset varchar(80) DEFAULT '' NOT NULL,
    enabled boolean DEFAULT false NOT NULL,
    portal_enabled boolean DEFAULT false NOT NULL,
    admin_enabled boolean DEFAULT false NOT NULL,
    jit_provision boolean DEFAULT false NOT NULL,
    default_team_id uuid DEFAULT '00000000-0000-0000-0000-000000000000' NOT NULL,
    secret_env varchar(128) DEFAULT '' NOT NULL,
    credential_version varchar(32) DEFAULT '' NOT NULL,
    credential_ciphertext text DEFAULT '' NOT NULL,
    credential_mask varchar(16) DEFAULT '' NOT NULL,
    credential_key_check varchar(64) DEFAULT '' NOT NULL,
    CHECK ((credential_version='' AND credential_ciphertext='' AND credential_mask='' AND credential_key_check='')
        OR (credential_version<>'' AND credential_ciphertext<>'' AND credential_mask<>'' AND length(credential_key_check)=64
            AND secret_env='' AND kind IN ('oidc','oauth2'))),
    CHECK (kind<>'oauth2' OR preset NOT IN ('github','linuxdo') OR NOT admin_enabled),
    config jsonb DEFAULT '{}'::jsonb NOT NULL CHECK (jsonb_typeof(config) = 'object'),
    create_time timestamptz DEFAULT statement_timestamp() NOT NULL,
    last_update_time timestamptz DEFAULT statement_timestamp() NOT NULL,
    deleted boolean DEFAULT false NOT NULL
);

CREATE TABLE external_identity (
    id uuid PRIMARY KEY DEFAULT gateway_uuid_v7(),
    provider_id varchar(128) NOT NULL REFERENCES external_identity_provider(id),
    external_subject varchar(512) NOT NULL CHECK (external_subject <> ''),
    external_username varchar(254) DEFAULT '' NOT NULL,
    user_id uuid NOT NULL,
    admin_login_approved boolean DEFAULT false NOT NULL,
    create_time timestamptz DEFAULT statement_timestamp() NOT NULL,
    last_update_time timestamptz DEFAULT statement_timestamp() NOT NULL,
    deleted boolean DEFAULT false NOT NULL
);
CREATE UNIQUE INDEX external_identity_subject ON external_identity(provider_id, external_subject) WHERE NOT deleted;
CREATE INDEX external_identity_user ON external_identity(user_id) WHERE NOT deleted;
CREATE INDEX external_identity_revoked_subject ON external_identity(provider_id, external_subject) WHERE deleted;

CREATE TABLE directory_sync_source (
    id varchar(128) PRIMARY KEY,
    name varchar(120) NOT NULL,
    kind text NOT NULL CHECK (kind IN ('ldap','feishu','dingtalk','wecom','scim')),
    identity_provider_id varchar(128) NOT NULL REFERENCES external_identity_provider(id),
    authoritative_for_disable boolean NOT NULL DEFAULT false,
    enabled boolean NOT NULL DEFAULT false,
    schedule_interval_minutes integer NOT NULL DEFAULT 60 CHECK (schedule_interval_minutes BETWEEN 1 AND 10080),
    max_disable_ratio numeric NOT NULL DEFAULT 0.20 CHECK (max_disable_ratio > 0 AND max_disable_ratio <= 1),
    max_disable_min_count integer NOT NULL DEFAULT 10 CHECK (max_disable_min_count > 0),
    secret_env varchar(128) NOT NULL DEFAULT '',
    config_version bigint NOT NULL DEFAULT 1,
    config jsonb NOT NULL DEFAULT '{}' CHECK (jsonb_typeof(config)='object'),
    scim_object_count integer NOT NULL DEFAULT 0 CHECK (scim_object_count >= 0),
    observed_grants text[] NOT NULL DEFAULT '{}',
    next_run_at timestamptz NOT NULL DEFAULT 'epoch',
    lease_owner varchar(128) NOT NULL DEFAULT '',
    lease_epoch bigint NOT NULL DEFAULT 0,
    lease_until timestamptz NOT NULL DEFAULT 'epoch',
    active_run_id uuid NOT NULL DEFAULT '00000000-0000-0000-0000-000000000000',
    create_time timestamptz NOT NULL DEFAULT statement_timestamp(),
    last_update_time timestamptz NOT NULL DEFAULT statement_timestamp(),
    deleted boolean NOT NULL DEFAULT false
);
CREATE INDEX directory_sync_due ON directory_sync_source(next_run_at,id) WHERE enabled AND NOT deleted AND kind<>'scim';
CREATE UNIQUE INDEX directory_sync_scim_secret ON directory_sync_source(secret_env)
    WHERE kind='scim' AND secret_env<>'' AND NOT deleted;

CREATE TABLE directory_sync_object (
    source_id varchar(128) NOT NULL REFERENCES directory_sync_source(id),
    object_type text NOT NULL CHECK (object_type IN ('user','group')),
    external_id varchar(512) NOT NULL CHECK (external_id<>''),
    scope_id varchar(512) NOT NULL DEFAULT 'default',
    local_id uuid NOT NULL,
    payload jsonb NOT NULL DEFAULT '{}' CHECK (jsonb_typeof(payload)='object'),
    create_time timestamptz NOT NULL DEFAULT statement_timestamp(),
    last_update_time timestamptz NOT NULL DEFAULT statement_timestamp(),
    deleted boolean NOT NULL DEFAULT false,
    PRIMARY KEY(source_id,object_type,external_id),
    UNIQUE(source_id,object_type,local_id)
);
-- IdPs resolve a user by case-insensitive userName before issuing a SCIM create or update.
CREATE INDEX directory_sync_user_name ON directory_sync_object(source_id,lower(payload->>'username'))
    WHERE object_type='user' AND NOT deleted;
-- SCIM displayName equality maps to different payload fields for Users and Groups.
CREATE INDEX directory_sync_user_display_name ON directory_sync_object(source_id,lower(payload->>'displayName'))
    WHERE object_type='user' AND NOT deleted;
CREATE INDEX directory_sync_group_name ON directory_sync_object(source_id,lower(payload->>'name'))
    WHERE object_type='group' AND NOT deleted;
-- SCIM group pages and membership diffs read users belonging to any of the requested groups.
CREATE INDEX directory_sync_user_groups ON directory_sync_object USING gin ((payload->'groups'))
    WHERE object_type='user' AND NOT deleted;

-- Each retained month can find an opaque run ID using its primary key; creation uses the same clock as other records.
CREATE TABLE directory_sync_run (
    id uuid NOT NULL,
    create_time timestamptz NOT NULL DEFAULT statement_timestamp(),
    source_id varchar(128) NOT NULL REFERENCES directory_sync_source(id),
    mode text NOT NULL CHECK (mode IN ('scheduled','manual','dry_run','scim')),
    status text NOT NULL DEFAULT 'running' CHECK (status IN ('running','succeeded','tripped_guardrail','failed')),
    config_version bigint NOT NULL,
    diff_digest varchar(64) NOT NULL DEFAULT '',
    stats jsonb NOT NULL DEFAULT '{}' CHECK (jsonb_typeof(stats)='object'),
    error_summary varchar(240) NOT NULL DEFAULT '',
    details jsonb NOT NULL DEFAULT '{}' CHECK (jsonb_typeof(details)='object'),
    audit_id bigint NOT NULL,
    audit_time timestamptz NOT NULL,
    last_update_time timestamptz NOT NULL DEFAULT statement_timestamp(),
    deleted boolean NOT NULL DEFAULT false,
    PRIMARY KEY(id,create_time)
) PARTITION BY RANGE(create_time);
CREATE INDEX directory_sync_run_source_time ON directory_sync_run(source_id,create_time DESC,id DESC) WHERE NOT deleted;

CREATE TABLE external_auth_state (
    issued_day date NOT NULL DEFAULT ((CURRENT_TIMESTAMP AT TIME ZONE 'UTC')::date),
    state_digest char(64) NOT NULL,
    provider_id varchar(128) NOT NULL REFERENCES external_identity_provider(id),
    provider_version timestamptz NOT NULL,
    audience varchar(8) NOT NULL CHECK (audience IN ('portal', 'admin')),
    browser_digest char(64) NOT NULL,
    nonce varchar(64) NOT NULL,
    code_verifier varchar(128) NOT NULL,
    invite_code varchar(64) DEFAULT '' NOT NULL,
    redirect_uri text NOT NULL,
    expires_at timestamptz NOT NULL DEFAULT (CURRENT_TIMESTAMP + interval '5 minutes'),
    consumed boolean NOT NULL DEFAULT false,
    create_time timestamptz NOT NULL DEFAULT statement_timestamp(),
    last_update_time timestamptz NOT NULL DEFAULT statement_timestamp(),
    deleted boolean NOT NULL DEFAULT false,
    PRIMARY KEY (state_digest, issued_day)
) PARTITION BY RANGE (issued_day);

CREATE TABLE account_email_verification (
    email varchar(254) NOT NULL,
    issued_day date DEFAULT CURRENT_DATE NOT NULL,
    token_digest char(64) NOT NULL,
    expires_at timestamptz NOT NULL,
    next_send_at timestamptz NOT NULL,
    attempts_left smallint DEFAULT 5 NOT NULL CHECK (attempts_left BETWEEN 0 AND 5),
    create_time timestamptz DEFAULT statement_timestamp() NOT NULL,
    last_update_time timestamptz DEFAULT statement_timestamp() NOT NULL,
    deleted boolean DEFAULT false NOT NULL,
    purpose varchar(24) DEFAULT 'signup' NOT NULL CHECK (purpose IN ('signup','password_reset','contact_email')),
    subject_id uuid DEFAULT '00000000-0000-0000-0000-000000000000' NOT NULL,
    subject_epoch bigint DEFAULT 0 NOT NULL,
    PRIMARY KEY (email, purpose, issued_day)
) PARTITION BY RANGE (issued_day);

CREATE TABLE account_email_quota (
    id smallint PRIMARY KEY CHECK (id = 1),
    window_start timestamptz NOT NULL,
    sent integer DEFAULT 0 NOT NULL CHECK (sent >= 0),
    create_time timestamptz DEFAULT statement_timestamp() NOT NULL,
    last_update_time timestamptz DEFAULT statement_timestamp() NOT NULL,
    deleted boolean DEFAULT false NOT NULL
);

CREATE TABLE alert_channel (
    id text NOT NULL,
    name text NOT NULL,
    kind text NOT NULL,
    encrypted_target bytea NOT NULL,
    display_target text NOT NULL,
    enabled boolean NOT NULL,
    create_time timestamp with time zone DEFAULT statement_timestamp() NOT NULL,
    last_update_time timestamp with time zone DEFAULT statement_timestamp() NOT NULL,
    deleted boolean DEFAULT false NOT NULL
);

CREATE TABLE alert_delivery (
    id uuid DEFAULT gateway_uuid_v7() NOT NULL,
    event_key text NOT NULL,
    rule_id text NOT NULL,
    channel_id text NOT NULL,
    severity text NOT NULL,
    summary text NOT NULL,
    status text DEFAULT 'pending'::text NOT NULL,
    attempts integer DEFAULT 0 NOT NULL,
    next_attempt timestamp with time zone DEFAULT now() NOT NULL,
    claim_id uuid DEFAULT '00000000-0000-0000-0000-000000000000'::uuid NOT NULL,
    sent_at timestamp with time zone DEFAULT '1970-01-01 00:00:00+00'::timestamp with time zone NOT NULL,
    create_time timestamp with time zone DEFAULT statement_timestamp() NOT NULL,
    last_update_time timestamp with time zone DEFAULT statement_timestamp() NOT NULL,
    deleted boolean DEFAULT false NOT NULL
);

COMMENT ON COLUMN alert_delivery.claim_id IS '待投递通知尚无领取人或发送成功时间，领取与重试按真实事件推进。';

COMMENT ON COLUMN alert_delivery.sent_at IS '待投递通知尚无领取人或发送成功时间，领取与重试按真实事件推进。';

CREATE TABLE alert_rule (
    id text NOT NULL,
    enabled boolean DEFAULT false NOT NULL,
    severity text NOT NULL,
    threshold numeric NOT NULL,
    last_scan_minute bigint DEFAULT '-1'::integer NOT NULL,
    secondary_threshold numeric DEFAULT '-1'::integer NOT NULL,
    channel_ids text[] DEFAULT '{}'::text[] NOT NULL,
    create_time timestamp with time zone DEFAULT statement_timestamp() NOT NULL,
    last_update_time timestamp with time zone DEFAULT statement_timestamp() NOT NULL,
    deleted boolean DEFAULT false NOT NULL,
    CONSTRAINT alert_rule_secondary_threshold_check CHECK (((secondary_threshold = ('-1'::integer)::numeric) OR ((secondary_threshold >= (0)::numeric) AND (secondary_threshold < 'Infinity'::numeric))))
);

COMMENT ON COLUMN alert_rule.secondary_threshold IS '-1 表示未显式配置第二阈值。';

CREATE TABLE batch_meter_item (
    usage_tokens bigint DEFAULT -1 NOT NULL,
    batch_id text NOT NULL,
    request_id text NOT NULL,
    delivered smallint DEFAULT '-1'::integer NOT NULL,
    create_time timestamp with time zone DEFAULT statement_timestamp() NOT NULL,
    last_update_time timestamp with time zone DEFAULT statement_timestamp() NOT NULL,
    deleted boolean DEFAULT false NOT NULL,
    CONSTRAINT batch_meter_item_delivered_check CHECK ((delivered = ANY (ARRAY['-1'::integer, 0, 1])))
);

COMMENT ON COLUMN batch_meter_item.delivered IS '结果尚未收齐时无法判定该行是否交付，成功和失败均为终态。';

CREATE TABLE async_task_resource (
    id character varying(72) NOT NULL,
    team_id uuid NOT NULL,
    kind text NOT NULL,
    endpoint_id text NOT NULL,
    public_model text NOT NULL,
    upstream_id text DEFAULT ''::text NOT NULL,
    purpose text NOT NULL,
    input_file_id text DEFAULT ''::text NOT NULL,
    media_submission jsonb DEFAULT '{}'::jsonb NOT NULL,
    created_at_ms bigint NOT NULL,
    submission_request_id uuid DEFAULT '00000000-0000-0000-0000-000000000000'::uuid NOT NULL,
    submission_media_limits jsonb DEFAULT '{}'::jsonb NOT NULL,
    conflicting_provider_task_id text DEFAULT ''::text NOT NULL,
    submission_attempt_id uuid DEFAULT '00000000-0000-0000-0000-000000000000'::uuid NOT NULL,
    submission_api text DEFAULT ''::text NOT NULL,
    submission_trace jsonb DEFAULT '{}'::jsonb NOT NULL,
    submission_retries integer DEFAULT 0 NOT NULL,
    dispatch_started_at timestamp with time zone DEFAULT '1970-01-01 00:00:00+00'::timestamp with time zone NOT NULL,
    submission_body bytea DEFAULT '\x'::bytea NOT NULL,
    next_recovery_at timestamp with time zone DEFAULT '1970-01-01 00:00:00+00'::timestamp with time zone NOT NULL,
    task_status text DEFAULT 'accepted'::text NOT NULL,
    status_observed_at timestamp with time zone DEFAULT now() NOT NULL,
    deleted boolean DEFAULT false NOT NULL,
    accounting_mode text DEFAULT 'full' NOT NULL CHECK (accounting_mode IN ('full','usage-only','off')),
    meter_status text DEFAULT 'pending'::text NOT NULL,
    next_poll_at timestamp with time zone DEFAULT now() NOT NULL,
    create_time timestamp with time zone DEFAULT statement_timestamp() NOT NULL,
    last_update_time timestamp with time zone DEFAULT statement_timestamp() NOT NULL,
    concurrency_key_id uuid DEFAULT '00000000-0000-0000-0000-000000000000'::uuid NOT NULL,
    concurrency_provider_key text DEFAULT ''::text NOT NULL,
    concurrency_customer_operation_id uuid DEFAULT '00000000-0000-0000-0000-000000000000'::uuid NOT NULL,
    concurrency_released_at timestamp with time zone DEFAULT '1970-01-01 00:00:00+00'::timestamp with time zone NOT NULL,
    concurrency_release_reason text DEFAULT ''::text NOT NULL,
    poll_deadline timestamptz DEFAULT TIMESTAMPTZ 'epoch' NOT NULL,
    timed_out_at timestamptz DEFAULT TIMESTAMPTZ 'epoch' NOT NULL,
    late_meter_claims smallint DEFAULT 0 NOT NULL CHECK (late_meter_claims BETWEEN 0 AND 3),
    CONSTRAINT async_task_resource_check CHECK ((((kind = ANY (ARRAY['file'::text, 'batch'::text])) AND (purpose = ANY (ARRAY['batch'::text, 'batch_output'::text]))) OR ((kind = 'media'::text) AND (purpose = 'media_task'::text) AND (input_file_id = ''::text)))),
    CONSTRAINT async_task_resource_media_submission_check CHECK ((jsonb_typeof(media_submission) = 'object'::text)),
    CONSTRAINT async_task_resource_submission_media_limits_check CHECK ((jsonb_typeof(submission_media_limits) = 'object'::text)),
    CONSTRAINT async_task_resource_submission_trace_check CHECK ((jsonb_typeof(submission_trace) = 'object'::text))
);

COMMENT ON TABLE async_task_resource IS '异步投递、文件 Batch、文件和媒体任务共用的资源、状态与计量归属。';

COMMENT ON COLUMN async_task_resource.poll_deadline IS '文件 Batch 和异步媒体共用的执行期限，未设时为 UTC epoch。';

COMMENT ON COLUMN async_task_resource.timed_out_at IS '首次记为执行超时的时刻，尚未超时为 UTC epoch。';

COMMENT ON COLUMN async_task_resource.upstream_id IS '未受理时没有供应商任务 ID。冲突 ID 仅在收到矛盾回执时产生，供定位和补偿。';

COMMENT ON COLUMN async_task_resource.input_file_id IS '文件 Batch 引用输入文件，媒体任务保留媒体提交。两种资源的凭证不同。';

COMMENT ON COLUMN async_task_resource.media_submission IS '文件 Batch 引用输入文件，媒体任务保留媒体提交。两种资源的凭证不同。';

COMMENT ON COLUMN async_task_resource.submission_request_id IS '只有创建任务的资源具有投递记录，文件没有这次投递。尝试身份和开始时间随实际领取确定。';

COMMENT ON COLUMN async_task_resource.submission_attempt_id IS '只有创建任务的资源具有投递记录，文件没有这次投递。尝试身份和开始时间随实际领取确定。';

COMMENT ON COLUMN async_task_resource.submission_api IS '只有创建任务的资源具有投递记录，文件没有这次投递。尝试身份和开始时间随实际领取确定。';

COMMENT ON COLUMN async_task_resource.dispatch_started_at IS '只有创建任务的资源具有投递记录，文件没有这次投递。尝试身份和开始时间随实际领取确定。';

COMMENT ON COLUMN async_task_resource.submission_body IS '待补偿保留非空创建正文。清理后正文为零字节，不再调度时 next_recovery_at 为 UTC epoch。';

COMMENT ON COLUMN async_task_resource.next_recovery_at IS '待补偿保留非空创建正文。清理后正文为零字节，不再调度时 next_recovery_at 为 UTC epoch。';

COMMENT ON COLUMN async_task_resource.submission_trace IS '只有创建任务的资源具有投递记录，文件没有这次投递。尝试身份和开始时间随实际领取确定。';

COMMENT ON COLUMN async_task_resource.submission_media_limits IS '受管媒体授权才有该快照，其他类型不使用媒体上限。';

COMMENT ON COLUMN async_task_resource.conflicting_provider_task_id IS '未受理时没有供应商任务 ID。冲突 ID 仅在收到矛盾回执时产生，供定位和补偿。';

COMMENT ON COLUMN async_task_resource.concurrency_key_id IS '只有实际取得的持久占位才绑定相应资源，释放事件发生后才有释放时间。';

COMMENT ON COLUMN async_task_resource.concurrency_provider_key IS '只有实际取得的持久占位才绑定相应资源，释放事件发生后才有释放时间。';

COMMENT ON COLUMN async_task_resource.concurrency_customer_operation_id IS '只有实际取得的持久占位才绑定相应资源，释放事件发生后才有释放时间。';

COMMENT ON COLUMN async_task_resource.concurrency_released_at IS '只有实际取得的持久占位才绑定相应资源，释放事件发生后才有释放时间。';

CREATE TABLE billing_adjustment (
    id uuid NOT NULL,
    request_id character varying(128) NOT NULL,
    attempt_id character varying(128) DEFAULT ''::character varying NOT NULL,
    currency text NOT NULL,
    amount numeric NOT NULL,
    reason text NOT NULL,
    operator_id uuid NOT NULL,
    recorded_at timestamp with time zone DEFAULT clock_timestamp() NOT NULL,
    create_time timestamp with time zone DEFAULT statement_timestamp() NOT NULL,
    last_update_time timestamp with time zone DEFAULT statement_timestamp() NOT NULL,
    deleted boolean DEFAULT false NOT NULL,
    CONSTRAINT billing_adjustment_amount_check CHECK ((amount <> (0)::numeric))
);

COMMENT ON COLUMN billing_adjustment.attempt_id IS '空串表示调整整笔应收。采购调账时 Control 核对该尝试属于原请求且已按指定币种计价。';

-- The first 48 bits of a canonical UUIDv7 are Unix milliseconds. A row cannot put that ID
-- in another week's unique index, even if the timestamp on a later report is wrong.
CREATE FUNCTION billing_uuid_week(id text) RETURNS date
LANGUAGE sql IMMUTABLE STRICT PARALLEL SAFE AS $$
    SELECT CASE WHEN length(id)=36 AND substr(id,9,1)='-' AND substr(id,14,2)='-7'
        AND substr(id,19,1)='-' AND substr(id,20,1) IN ('8','9','a','b') AND substr(id,24,1)='-'
        AND length(replace(id,'-',''))=32 AND translate(replace(id,'-',''),'0123456789abcdef','')=''
        THEN date_trunc('week',to_timestamp(('x'||replace(left(id,13),'-',''))::bit(48)::bigint/1000)
             AT TIME ZONE 'UTC')::date END
$$;

-- The online week directory survives manual DETACH. Only opaque identities need a routing receipt.
CREATE TABLE billing_ledger_week (
    ledger_week date PRIMARY KEY CHECK (extract(isodow FROM ledger_week)=1),
    archived boolean DEFAULT false NOT NULL,
    archived_counts bigint[] DEFAULT '{}' NOT NULL,
    create_time timestamptz DEFAULT statement_timestamp() NOT NULL,
    last_update_time timestamptz DEFAULT statement_timestamp() NOT NULL,
    deleted boolean DEFAULT false NOT NULL,
    history_extra_days date[] DEFAULT '{}' NOT NULL,
    archived_relids oid[] DEFAULT '{}' NOT NULL,
    last_check jsonb DEFAULT '{}' NOT NULL
);

-- Only a confirmed operator can release an interrupted external maintenance command's slot.
CREATE TABLE storage_repack_job (
    id uuid PRIMARY KEY,
    ledger_week date NOT NULL CHECK (extract(isodow FROM ledger_week)=1),
    operator_id uuid NOT NULL,
    acknowledge_extra_disk boolean DEFAULT false NOT NULL,
    status text DEFAULT 'queued' NOT NULL CHECK (status IN ('queued','running','interrupted','completed','skipped_lock_timeout','failed')),
    results jsonb DEFAULT '[]' NOT NULL,
    started_at timestamptz DEFAULT 'epoch' NOT NULL,
    finished_at timestamptz DEFAULT 'epoch' NOT NULL,
    create_time timestamptz DEFAULT statement_timestamp() NOT NULL,
    last_update_time timestamptz DEFAULT statement_timestamp() NOT NULL,
    deleted boolean DEFAULT false NOT NULL
);
CREATE UNIQUE INDEX storage_one_repack ON storage_repack_job ((true))
    WHERE status IN ('queued','running','interrupted') AND NOT deleted;

CREATE TABLE billing_reference_week (
    kind text NOT NULL,
    reference text NOT NULL,
    ledger_week date NOT NULL CHECK (extract(isodow FROM ledger_week)=1),
    create_time timestamptz DEFAULT statement_timestamp() NOT NULL,
    last_update_time timestamptz DEFAULT statement_timestamp() NOT NULL,
    deleted boolean DEFAULT false NOT NULL,
    PRIMARY KEY (kind,reference)
);

CREATE TABLE billing_archived_receivable (
    team_id uuid NOT NULL,
    currency text NOT NULL,
    ledger_week date NOT NULL CHECK (extract(isodow FROM ledger_week)=1),
    amount numeric NOT NULL,
    create_time timestamptz DEFAULT statement_timestamp() NOT NULL,
    last_update_time timestamptz DEFAULT statement_timestamp() NOT NULL,
    deleted boolean DEFAULT false NOT NULL,
    PRIMARY KEY (team_id,currency,ledger_week)
);

CREATE TABLE billing_attempt (
    ledger_week date DEFAULT date_trunc('week',statement_timestamp() AT TIME ZONE 'UTC')::date NOT NULL CHECK (extract(isodow FROM ledger_week)=1),
    request_id character varying(128) NOT NULL,
    CONSTRAINT billing_attempt_identity_week CHECK (ledger_week=billing_uuid_week(request_id)),
    attempt_id character varying(128) NOT NULL,
    started_at timestamp with time zone DEFAULT '1970-01-01 00:00:00+00'::timestamp with time zone NOT NULL,
    provider_id text DEFAULT ''::text NOT NULL,
    endpoint_id text DEFAULT ''::text NOT NULL,
    public_model text DEFAULT ''::text NOT NULL,
    usage_status text NOT NULL,
    cache_hit bigint DEFAULT '-1'::integer NOT NULL,
    cache_miss bigint DEFAULT '-1'::integer NOT NULL,
    cache_write bigint DEFAULT '-1'::integer NOT NULL,
    cache_write_1h bigint DEFAULT '-1'::integer NOT NULL,
    output_tokens bigint DEFAULT '-1'::integer NOT NULL,
    purchase_status text NOT NULL,
    purchase_currency text DEFAULT ''::text NOT NULL,
    purchase_amount numeric DEFAULT '-1'::integer NOT NULL,
    purchase_quote jsonb DEFAULT '{}'::jsonb NOT NULL,
    create_time timestamp with time zone DEFAULT statement_timestamp() NOT NULL,
    last_update_time timestamp with time zone DEFAULT statement_timestamp() NOT NULL,
    deleted boolean DEFAULT false NOT NULL,
    start_fact jsonb DEFAULT '{}'::jsonb NOT NULL,
    finish_fact jsonb DEFAULT '{}'::jsonb NOT NULL,
    start_fingerprint bytea DEFAULT ''::bytea NOT NULL CHECK (octet_length(start_fingerprint) IN (0,32)),
    finish_fingerprint bytea DEFAULT ''::bytea NOT NULL CHECK (octet_length(finish_fingerprint) IN (0,32)),
    ttft_ms bigint DEFAULT '-1'::integer NOT NULL,
    ttft_api text DEFAULT ''::text NOT NULL,
    ttft_at timestamp with time zone DEFAULT '1970-01-01 00:00:00+00'::timestamp with time zone NOT NULL,
    CONSTRAINT billing_attempt_ttft_ms_check CHECK (ttft_ms >= -1),
    CONSTRAINT billing_attempt_attempt_id_check CHECK (((attempt_id)::text <> ''::text)),
    CONSTRAINT billing_attempt_cache_hit_check CHECK ((cache_hit >= '-1'::integer)),
    CONSTRAINT billing_attempt_cache_miss_check CHECK ((cache_miss >= '-1'::integer)),
    CONSTRAINT billing_attempt_cache_write_1h_check CHECK ((cache_write_1h >= '-1'::integer)),
    CONSTRAINT billing_attempt_cache_write_check CHECK ((cache_write >= '-1'::integer)),
    CONSTRAINT billing_attempt_check CHECK ((((purchase_amount = ('-1'::integer)::numeric) AND (purchase_status <> 'priced'::text)) OR ((purchase_amount >= (0)::numeric) AND (purchase_amount < 'Infinity'::numeric)))),
    CONSTRAINT billing_attempt_output_tokens_check CHECK ((output_tokens >= '-1'::integer)),
    CONSTRAINT billing_attempt_purchase_quote_check CHECK ((jsonb_typeof(purchase_quote) = 'object'::text))
) PARTITION BY RANGE (ledger_week);

COMMENT ON COLUMN billing_attempt.started_at IS '跨节点凭证可乱序或缺字段。补报前保留未知的尝试时间和归属。';

COMMENT ON COLUMN billing_attempt.provider_id IS '跨节点凭证可乱序或缺字段。补报前保留未知的尝试时间和归属。';

COMMENT ON COLUMN billing_attempt.endpoint_id IS '跨节点凭证可乱序或缺字段。补报前保留未知的尝试时间和归属。';

COMMENT ON COLUMN billing_attempt.public_model IS '跨节点凭证可乱序或缺字段。补报前保留未知的尝试时间和归属。';

COMMENT ON COLUMN billing_attempt.cache_hit IS '-1 表示缺少该项供应商计量，0 表示实测为零。';

COMMENT ON COLUMN billing_attempt.cache_miss IS '-1 表示缺少该项供应商计量，0 表示实测为零。';

COMMENT ON COLUMN billing_attempt.cache_write IS '-1 表示缺少该项供应商计量，0 表示实测为零。';

COMMENT ON COLUMN billing_attempt.cache_write_1h IS '-1 表示缺少该项供应商计量，0 表示实测为零。';

COMMENT ON COLUMN billing_attempt.output_tokens IS '-1 表示缺少该项供应商计量，0 表示实测为零。';

COMMENT ON COLUMN billing_attempt.purchase_currency IS '采购成本按请求时刻取价。缺省单价按零并保留来源，未收到证据时快照为空对象。';

COMMENT ON COLUMN billing_attempt.purchase_amount IS '-1 表示尚无已确认采购金额，0 表示已知成本为零。';

COMMENT ON COLUMN billing_attempt.purchase_quote IS '采购计价保留命中的价卡版本、实际计费数量与缺省零价来源。价卡按原版本读取。';

CREATE TABLE billing_credit_receipt (
    team_id uuid NOT NULL,
    reference uuid NOT NULL,
    currency character varying(3) NOT NULL,
    amount numeric NOT NULL,
    reason text NOT NULL,
    operator_id uuid NOT NULL,
    create_time timestamp with time zone DEFAULT statement_timestamp() NOT NULL,
    last_update_time timestamp with time zone DEFAULT statement_timestamp() NOT NULL,
    deleted boolean DEFAULT false NOT NULL,
    CONSTRAINT billing_credit_receipt_amount_check CHECK ((amount > (0)::numeric))
);

CREATE TABLE billing_evidence (
    request_id character varying(128) NOT NULL,
    event text NOT NULL,
    attempt_key character varying(128) NOT NULL,
    fingerprint bytea NOT NULL,
    payload json NOT NULL,
    create_time timestamp with time zone DEFAULT statement_timestamp() NOT NULL,
    last_update_time timestamp with time zone DEFAULT statement_timestamp() NOT NULL,
    deleted boolean DEFAULT false NOT NULL,
    evidence_day date NOT NULL
) PARTITION BY RANGE (evidence_day);

COMMENT ON COLUMN billing_attempt.ttft_ms IS '-1 表示尚无首个模型输出计时，0 毫秒是有效样本。';

CREATE TABLE billing_native_owner (
    request_id character varying(128) NOT NULL,
    key_id uuid NOT NULL,
    create_time timestamp with time zone DEFAULT statement_timestamp() NOT NULL,
    last_update_time timestamp with time zone DEFAULT statement_timestamp() NOT NULL,
    deleted boolean DEFAULT false NOT NULL
);

CREATE TABLE billing_native_usage (
    bound_hold_request text DEFAULT '' NOT NULL,
    endpoint_id text NOT NULL,
    event_kind text NOT NULL,
    item_id text NOT NULL,
    request_id text NOT NULL,
    attempt_id text NOT NULL,
    observed_at timestamp with time zone NOT NULL,
    billing_id text DEFAULT ('native-'::text || (gateway_uuid_v7())::text) NOT NULL,
    origin jsonb DEFAULT '{}'::jsonb NOT NULL,
    delivery jsonb DEFAULT '{}'::jsonb NOT NULL,
    evidence_rank smallint NOT NULL,
    conflict_payload jsonb DEFAULT '{}'::jsonb NOT NULL,
    payload jsonb NOT NULL,
    create_time timestamp with time zone DEFAULT statement_timestamp() NOT NULL,
    last_update_time timestamp with time zone DEFAULT statement_timestamp() NOT NULL,
    deleted boolean DEFAULT false NOT NULL,
    CONSTRAINT billing_native_usage_conflict_payload_check CHECK ((jsonb_typeof(conflict_payload) = 'object'::text)),
    CONSTRAINT billing_native_usage_delivery_check CHECK ((jsonb_typeof(delivery) = 'object'::text)),
    CONSTRAINT billing_native_usage_origin_check CHECK ((jsonb_typeof(origin) = 'object'::text))
);

COMMENT ON COLUMN billing_native_usage.origin IS '供应商和入口的凭证可独立到达。第三份凭证仅在发生冲突时保留。';

COMMENT ON COLUMN billing_native_usage.delivery IS '供应商和入口的凭证可独立到达。第三份凭证仅在发生冲突时保留。';

COMMENT ON COLUMN billing_native_usage.conflict_payload IS '供应商和入口的凭证可独立到达。第三份凭证仅在发生冲突时保留。';

CREATE TABLE billing_request (
    ledger_week date DEFAULT date_trunc('week',statement_timestamp() AT TIME ZONE 'UTC')::date NOT NULL CHECK (extract(isodow FROM ledger_week)=1),
    request_id character varying(128) NOT NULL,
    CONSTRAINT billing_request_identity_week CHECK (ledger_week=billing_uuid_week(request_id)),
    first_seen_at timestamp with time zone NOT NULL,
    accepted_at timestamp with time zone DEFAULT '1970-01-01 00:00:00+00'::timestamp with time zone NOT NULL,
    team_id uuid DEFAULT '00000000-0000-0000-0000-000000000000'::uuid NOT NULL,
    public_model text DEFAULT ''::text NOT NULL,
    delivered_attempt_id character varying(128) DEFAULT ''::character varying NOT NULL,
    sale_status text DEFAULT 'awaiting_outcome'::text NOT NULL,
    sale_currency text DEFAULT ''::text NOT NULL,
    sale_amount numeric DEFAULT '-1'::integer NOT NULL,
    sale_quote jsonb DEFAULT '{}'::jsonb NOT NULL,
    key_id uuid DEFAULT '00000000-0000-0000-0000-000000000000'::uuid NOT NULL,
    create_time timestamp with time zone DEFAULT statement_timestamp() NOT NULL,
    last_update_time timestamp with time zone DEFAULT statement_timestamp() NOT NULL,
    deleted boolean DEFAULT false NOT NULL,
    hold_team_id uuid DEFAULT '00000000-0000-0000-0000-000000000000'::uuid NOT NULL,
    hold_public_model text DEFAULT ''::text NOT NULL,
    hold_api text DEFAULT ''::text NOT NULL,
    hold_endpoints text[] DEFAULT '{}'::text[] NOT NULL,
    hold_accepted_at timestamp with time zone DEFAULT '1970-01-01 00:00:00+00'::timestamp with time zone NOT NULL,
    hold_amount numeric DEFAULT 0 NOT NULL,
    hold_gateway_instance text DEFAULT ''::text NOT NULL,
    hold_max_input_tokens bigint DEFAULT '-1'::integer NOT NULL,
    hold_max_output_tokens bigint DEFAULT '-1'::integer NOT NULL,
    hold_media_limits jsonb DEFAULT '{}'::jsonb NOT NULL,
    hold_native_billing_id character varying(128) DEFAULT ''::character varying NOT NULL,
    hold_realtime_limits integer[] DEFAULT '{}'::integer[] NOT NULL,
    hold_tokens_only boolean DEFAULT false NOT NULL,
    hold_state text DEFAULT 'none'::text NOT NULL,
    hold_reason text DEFAULT ''::text NOT NULL,
    hold_review_amount numeric DEFAULT '-1'::integer NOT NULL,
    hold_review_currency text DEFAULT ''::text NOT NULL,
    hold_wallet_backed boolean DEFAULT true NOT NULL,
    hold_currency character varying(3) DEFAULT ''::character varying NOT NULL,
    hold_key_id uuid DEFAULT '00000000-0000-0000-0000-000000000000'::uuid NOT NULL,
    hold_created_at timestamp with time zone DEFAULT '1970-01-01 00:00:00+00'::timestamp with time zone NOT NULL,
    hold_updated_at timestamp with time zone DEFAULT '1970-01-01 00:00:00+00'::timestamp with time zone NOT NULL,
    hold_deleted boolean DEFAULT false NOT NULL,
    hold_batch_parent uuid DEFAULT '00000000-0000-0000-0000-000000000000'::uuid NOT NULL,
    hold_batch_custom_hash text DEFAULT ''::text NOT NULL,
    hold_realtime_session text DEFAULT ''::text NOT NULL,
    hold_realtime_armed boolean DEFAULT false NOT NULL,
    outcome_fact jsonb DEFAULT '{}'::jsonb NOT NULL,
    outcome_fingerprint bytea DEFAULT ''::bytea NOT NULL CHECK (octet_length(outcome_fingerprint) IN (0,32)),
    hold_lease_id uuid DEFAULT '00000000-0000-0000-0000-000000000000' NOT NULL,
    CONSTRAINT billing_request_hold_amount_check CHECK ((hold_amount >= (0)::numeric)),
    CONSTRAINT billing_request_hold_check CHECK (((hold_batch_parent = '00000000-0000-0000-0000-000000000000'::uuid) = (hold_batch_custom_hash = ''::text))),
    CONSTRAINT billing_request_hold_max_input_tokens_check CHECK ((hold_max_input_tokens >= '-1'::integer)),
    CONSTRAINT billing_request_hold_max_output_tokens_check CHECK ((hold_max_output_tokens >= '-1'::integer)),
    CONSTRAINT billing_request_hold_media_limits_check CHECK ((jsonb_typeof(hold_media_limits) = 'object'::text)),
    CONSTRAINT billing_request_hold_realtime_limits_check CHECK ((cardinality(hold_realtime_limits) = ANY (ARRAY[0, 3]))),
    CONSTRAINT billing_request_hold_review_amount_check CHECK (((hold_review_amount = ('-1'::integer)::numeric) OR ((hold_review_amount >= (0)::numeric) AND (hold_review_amount < 'Infinity'::numeric)))),
    CONSTRAINT billing_request_hold_state_check CHECK ((hold_state = ANY (ARRAY['none'::text, 'held'::text, 'review'::text, 'released'::text, 'settled'::text]))),
    CONSTRAINT billing_request_check CHECK ((((sale_amount = ('-1'::integer)::numeric) AND (sale_status <> 'priced'::text)) OR ((sale_amount >= (0)::numeric) AND (sale_amount < 'Infinity'::numeric)))),
    CONSTRAINT billing_request_request_id_check CHECK (((request_id)::text <> ''::text)),
    CONSTRAINT billing_request_sale_quote_check CHECK ((jsonb_typeof(sale_quote) = 'object'::text))
) PARTITION BY RANGE (ledger_week);

COMMENT ON COLUMN billing_request.accepted_at IS '账务行可先由 Protocol 凭证创建，需等待入口确认归属、受理和最终交付尝试。';

COMMENT ON COLUMN billing_request.team_id IS '账务行可先由 Protocol 凭证创建，需等待入口确认归属、受理和最终交付尝试。';

COMMENT ON COLUMN billing_request.public_model IS '账务行可先由 Protocol 凭证创建，需等待入口确认归属、受理和最终交付尝试。';

COMMENT ON COLUMN billing_request.delivered_attempt_id IS '账务行可先由 Protocol 凭证创建，需等待入口确认归属、受理和最终交付尝试。';

COMMENT ON COLUMN billing_request.sale_currency IS '应收尚未取得适用价目时没有币种或取价凭证。';

COMMENT ON COLUMN billing_request.sale_amount IS '-1 表示尚无已确认应收金额，0 表示已知应收为零。';

COMMENT ON COLUMN billing_request.sale_quote IS '按成交时的价卡、绑定、合同规则及折扣版本回看报价。未取价时为空对象。';

COMMENT ON COLUMN billing_request.key_id IS '账务行可先由 Protocol 凭证创建，需等待入口确认归属、受理和最终交付尝试。';

COMMENT ON COLUMN billing_request.hold_public_model IS '未派发的释放凭证可先于原授权入库，缺少的归属和准入时间不能当作已知。';

COMMENT ON COLUMN billing_request.hold_api IS '未派发的释放凭证可先于原授权入库，缺少的归属和准入时间不能当作已知。';

COMMENT ON COLUMN billing_request.hold_accepted_at IS '未派发的释放凭证可先于原授权入库，缺少的归属和准入时间不能当作已知。';

COMMENT ON COLUMN billing_request.hold_max_input_tokens IS '-1 表示本次资金授权没有该项 token 上限。';

COMMENT ON COLUMN billing_request.hold_max_output_tokens IS '-1 表示本次资金授权没有该项 token 上限。';

COMMENT ON COLUMN billing_request.hold_review_amount IS '-1 表示没有已知待核金额。';

COMMENT ON COLUMN billing_request.hold_review_currency IS '待核币种随取价凭证确定。先到达的释放凭证可没有原授权币种。';

COMMENT ON COLUMN billing_request.hold_gateway_instance IS '未派发的释放凭证可先于原授权入库，缺少的归属和准入时间不能当作已知。';

COMMENT ON COLUMN billing_request.hold_media_limits IS '媒体和逐轮实时授权各自保存该业务的可执行上限，其他授权不带该快照。';

COMMENT ON COLUMN billing_request.hold_native_billing_id IS '分项资金凭证按业务绑定原生账单、Batch 父任务及行标识、实时会话。单次请求没有这些关联。';

COMMENT ON COLUMN billing_request.hold_currency IS '待核币种随取价凭证确定。先到达的释放凭证可没有原授权币种。';

COMMENT ON COLUMN billing_request.hold_key_id IS '未派发的释放凭证可先于原授权入库，缺少的归属和准入时间不能当作已知。';

COMMENT ON COLUMN billing_request.hold_batch_parent IS '分项资金凭证按业务绑定原生账单、Batch 父任务及行标识、实时会话。单次请求没有这些关联。';

COMMENT ON COLUMN billing_request.hold_batch_custom_hash IS '分项资金凭证按业务绑定原生账单、Batch 父任务及行标识、实时会话。单次请求没有这些关联。';

COMMENT ON COLUMN billing_request.hold_realtime_session IS '分项资金凭证按业务绑定原生账单、Batch 父任务及行标识、实时会话。单次请求没有这些关联。';

COMMENT ON COLUMN billing_request.hold_realtime_limits IS '媒体和逐轮实时授权各自保存该业务的可执行上限，其他授权不带该快照。';

COMMENT ON COLUMN billing_request.hold_state IS 'none 表示此次请求没有冻结。每个 Batch 条目或 Realtime 回复以各自的请求号登记冻结。';

CREATE TABLE billing_supplier_statement (
    endpoint_id text NOT NULL,
    reference text NOT NULL,
    received_at timestamp with time zone DEFAULT clock_timestamp() NOT NULL,
    statement jsonb NOT NULL,
    first_comparison jsonb NOT NULL,
    operator_id uuid NOT NULL,
    create_time timestamp with time zone DEFAULT statement_timestamp() NOT NULL,
    last_update_time timestamp with time zone DEFAULT statement_timestamp() NOT NULL,
    deleted boolean DEFAULT false NOT NULL
);

CREATE TABLE billing_wallet (
    team_id uuid NOT NULL,
    currency character varying(3) NOT NULL,
    balance numeric DEFAULT 0 NOT NULL,
    reserved numeric DEFAULT 0 NOT NULL,
    create_time timestamp with time zone DEFAULT statement_timestamp() NOT NULL,
    last_update_time timestamp with time zone DEFAULT statement_timestamp() NOT NULL,
    deleted boolean DEFAULT false NOT NULL,
    lease_recall_at timestamptz DEFAULT 'epoch' NOT NULL,
    CONSTRAINT billing_wallet_check CHECK (((reserved >= (0)::numeric) AND (reserved <= balance)))
);

CREATE TABLE billing_prepaid_lease (
    holder_epoch bigint DEFAULT 0 NOT NULL CHECK (holder_epoch >= 0),
    id uuid NOT NULL,
    team_id uuid NOT NULL,
    holder varchar(128) NOT NULL,
    ledger_week date NOT NULL CHECK (extract(isodow FROM ledger_week)=1),
    PRIMARY KEY (ledger_week, id),
    -- billing_uuid_week returns NULL for other UUID versions. Reject them as well as a mismatched week.
    CONSTRAINT prepaid_lease_identity_week CHECK (ledger_week IS NOT DISTINCT FROM billing_uuid_week(id::text)),
    currency varchar(3) NOT NULL,
    public_model text NOT NULL,
    api text NOT NULL,
    endpoints text[] NOT NULL,
    requested_output bigint DEFAULT -1 NOT NULL,
    max_input bigint NOT NULL,
    max_output bigint NOT NULL,
    per_request numeric NOT NULL CHECK (per_request > 0),
    amount numeric NOT NULL CHECK (amount >= per_request),
    transferred numeric DEFAULT 0 NOT NULL CHECK (transferred >= 0 AND transferred <= amount),
    returned numeric DEFAULT -1 NOT NULL CHECK (returned = -1 OR returned BETWEEN 0 AND amount - transferred),
    released numeric DEFAULT 0 NOT NULL CHECK (released BETWEEN 0 AND amount),
    forced boolean DEFAULT false NOT NULL,
    quote_at timestamptz NOT NULL,
    valid_until timestamptz NOT NULL,
    recover_at timestamptz NOT NULL,
    create_time timestamptz DEFAULT statement_timestamp() NOT NULL,
    last_update_time timestamptz DEFAULT statement_timestamp() NOT NULL,
    deleted boolean DEFAULT false NOT NULL
) PARTITION BY RANGE (ledger_week);
CREATE INDEX prepaid_lease_outstanding ON billing_prepaid_lease (team_id, holder, currency)
    WHERE NOT forced AND NOT deleted AND amount > transferred + released;
CREATE INDEX prepaid_lease_recovery ON billing_prepaid_lease (recover_at)
    WHERE NOT forced AND NOT deleted AND amount > transferred + released;

CREATE TABLE billing_wallet_entry (
    ledger_week date DEFAULT date_trunc('week',statement_timestamp() AT TIME ZONE 'UTC')::date NOT NULL CHECK (extract(isodow FROM ledger_week)=1),
    team_id uuid NOT NULL,
    kind text NOT NULL,
    reference text NOT NULL,
    CONSTRAINT billing_sale_identity_week CHECK (kind<>'sale' OR ledger_week=billing_uuid_week(reference)),
    request_id character varying(128) DEFAULT ''::character varying NOT NULL,
    amount numeric NOT NULL,
    reason text DEFAULT ''::text NOT NULL,
    operator_id text DEFAULT 'SYSTEM' NOT NULL,
    create_time timestamp with time zone DEFAULT statement_timestamp() NOT NULL,
    last_update_time timestamp with time zone DEFAULT statement_timestamp() NOT NULL,
    deleted boolean DEFAULT false NOT NULL,
    CONSTRAINT billing_wallet_entry_check CHECK (CASE WHEN operator_id = 'SYSTEM' THEN kind IN ('sale', 'redemption', 'recharge', 'bonus', 'referral_bonus', 'checkin_bonus')
        ELSE kind IN ('funding', 'adjustment') AND operator_id::uuid <> '00000000-0000-0000-0000-000000000000'::uuid END),
    CONSTRAINT billing_wallet_entry_kind_check CHECK ((kind = ANY (ARRAY['funding'::text, 'sale'::text, 'adjustment'::text, 'redemption'::text, 'recharge'::text, 'bonus'::text, 'referral_bonus'::text, 'checkin_bonus'::text])))
) PARTITION BY RANGE (ledger_week);

COMMENT ON COLUMN billing_wallet_entry.request_id IS '按模型请求扣费时必须关联原请求。人工充值和兑换不产生模型请求。';

COMMENT ON COLUMN billing_wallet_entry.operator_id IS '自动扣款和兑换入账记 SYSTEM，人工充值与调账记当前运营账号的 UUID。';

CREATE TABLE routing_business_pool (
    id uuid NOT NULL,
    audience text DEFAULT '-1'::text NOT NULL,
    public_model character varying(256) NOT NULL,
    api character varying(80) NOT NULL,
    business_id character varying(128) DEFAULT ''::character varying NOT NULL,
    endpoints text[] NOT NULL,
    create_time timestamp with time zone DEFAULT statement_timestamp() NOT NULL,
    last_update_time timestamp with time zone DEFAULT statement_timestamp() NOT NULL,
    deleted boolean DEFAULT false NOT NULL,
    routing_policy jsonb DEFAULT '{}'::jsonb NOT NULL,
    CONSTRAINT routing_business_pool_audience_check CHECK (CASE
        WHEN left(audience, 5) = 'team:' THEN audience = ('team:' || substr(audience, 6)::uuid::text)
        WHEN left(audience, 6) = 'group:' THEN length(audience) > 6
        ELSE audience = '-1'
    END),
    CONSTRAINT routing_business_pool_routing_policy_check CHECK ((jsonb_typeof(routing_policy) = 'object'::text))
);

COMMENT ON COLUMN routing_business_pool.business_id IS '空串匹配缺省业务。';

COMMENT ON COLUMN routing_business_pool.routing_policy IS '未配置动态策略时按有序候选选路，显式策略采用加权抽样。';

COMMENT ON COLUMN routing_business_pool.audience IS '-1 为全局，team: 和 group: 分别选择指定团队和客户组。';

CREATE TABLE catalog_endpoint (
    provider_concurrency_key text DEFAULT '' NOT NULL,
    id character varying(256) NOT NULL,
    provider_id character varying(256) NOT NULL,
    model_id character varying(256) NOT NULL,
    upstream_model character varying(256) DEFAULT ''::character varying NOT NULL,
    provider_endpoint_id character varying(256) DEFAULT ''::character varying NOT NULL,
    protocols text[] NOT NULL,
    protocol_conversions text DEFAULT '{}'::text NOT NULL,
    capability_support jsonb DEFAULT '{}'::jsonb NOT NULL,
    probe_capabilities jsonb DEFAULT '{}'::jsonb NOT NULL,
    retired_protocols text[] DEFAULT '{}'::text[] NOT NULL,
    approved_protocols text[] DEFAULT '{}'::text[] NOT NULL,
    validation_status text DEFAULT 'pending'::text NOT NULL,
    validation_error text DEFAULT ''::text NOT NULL,
    enabled boolean NOT NULL,
    profile character varying(128) DEFAULT ''::character varying NOT NULL,
    request_profiles text DEFAULT '{}'::text NOT NULL,
    request_stream_usage smallint DEFAULT '-1'::integer NOT NULL,
    api_key_env character varying(128) DEFAULT ''::character varying NOT NULL,
    credential_version text DEFAULT '' NOT NULL,
    credential_ciphertext text DEFAULT '' NOT NULL,
    credential_mask text DEFAULT '' NOT NULL,
    credential_fingerprint text DEFAULT '' NOT NULL,
    CHECK ((credential_version='' AND credential_ciphertext='' AND credential_mask='' AND credential_fingerprint='')
        OR (credential_version<>'' AND credential_ciphertext<>'' AND credential_mask<>'' AND credential_fingerprint<>'' AND api_key_env='')),
    outbound jsonb DEFAULT '{}'::jsonb NOT NULL,
    compat_transform jsonb DEFAULT '{}'::jsonb NOT NULL,
    latest_probe jsonb DEFAULT '{}'::jsonb NOT NULL,
    create_time timestamp with time zone DEFAULT statement_timestamp() NOT NULL,
    last_update_time timestamp with time zone DEFAULT statement_timestamp() NOT NULL,
    deleted boolean DEFAULT false NOT NULL,
    prepaid_media_limits jsonb DEFAULT '{}'::jsonb NOT NULL CHECK (jsonb_typeof(prepaid_media_limits) = 'object'),
    batch_timeout_release_concurrency boolean DEFAULT false NOT NULL,
    CONSTRAINT catalog_endpoint_compat_transform_check CHECK ((jsonb_typeof(compat_transform) = 'object'::text)),
    CONSTRAINT catalog_endpoint_latest_probe_check CHECK ((jsonb_typeof(latest_probe) = 'object'::text)),
    CONSTRAINT catalog_endpoint_outbound_check CHECK ((jsonb_typeof(outbound) = 'object'::text)),
    CONSTRAINT catalog_endpoint_protocols_check CHECK ((cardinality(protocols) > 0)),
    CONSTRAINT catalog_endpoint_request_stream_usage_check CHECK ((request_stream_usage = ANY (ARRAY['-1'::integer, 0, 1]))),
    CONSTRAINT catalog_endpoint_validation_status_check CHECK ((validation_status = ANY (ARRAY['pending'::text, 'passed'::text, 'failed'::text, 'rechecking'::text])))
);

COMMENT ON COLUMN catalog_endpoint.request_stream_usage IS '-1 按协议适配器规则处理，1 要求 SSE 用量，0 不主动要求。';

COMMENT ON COLUMN catalog_endpoint.compat_transform IS '原生出站和兼容策略可继承本地配置。未探测时没有供应商报告。';

COMMENT ON COLUMN catalog_endpoint.outbound IS '原生出站和兼容策略可继承本地配置。未探测时没有供应商报告。';

COMMENT ON COLUMN catalog_endpoint.latest_probe IS '原生出站和兼容策略可继承本地配置。未探测时没有供应商报告。';

CREATE TABLE catalog_model (
    id character varying(256) NOT NULL,
    vendor_id character varying(256) NOT NULL,
    model_code character varying(256) NOT NULL,
    display_name character varying(256) NOT NULL,
    category character varying(80) NOT NULL,
    description text DEFAULT ''::text NOT NULL,
    version character varying(128) DEFAULT ''::character varying NOT NULL,
    release_date date DEFAULT '1970-01-01'::date NOT NULL,
    release_month character varying(7) DEFAULT ''::character varying NOT NULL,
    lifecycle character varying(80) DEFAULT ''::character varying NOT NULL,
    tags text[] DEFAULT '{}'::text[] NOT NULL,
    documentation_url text DEFAULT ''::text NOT NULL,
    license character varying(256) DEFAULT ''::character varying NOT NULL,
    context_window bigint DEFAULT '-1'::integer NOT NULL,
    max_output_tokens bigint DEFAULT '-1'::integer NOT NULL,
    input_modalities text[] DEFAULT '{}'::text[] NOT NULL,
    output_modalities text[] DEFAULT '{}'::text[] NOT NULL,
    capabilities text[] DEFAULT '{}'::text[] NOT NULL,
    create_time timestamp with time zone DEFAULT statement_timestamp() NOT NULL,
    last_update_time timestamp with time zone DEFAULT statement_timestamp() NOT NULL,
    deleted boolean DEFAULT false NOT NULL,
    CONSTRAINT catalog_model_context_window_check CHECK (((context_window = '-1'::integer) OR (context_window > 0))),
    CONSTRAINT catalog_model_max_output_tokens_check CHECK (((max_output_tokens = '-1'::integer) OR (max_output_tokens > 0)))
);

COMMENT ON COLUMN catalog_model.release_date IS '供应商可能只发布月份，未知日不能参与按确切日期的展示与筛选。';

COMMENT ON COLUMN catalog_model.context_window IS '-1 表示规格未知，须有正数上界才能据此预扣。';

COMMENT ON COLUMN catalog_model.max_output_tokens IS '-1 表示规格未知，须有正数上界才能据此预扣。';

CREATE TABLE catalog_provider (
    id character varying(256) NOT NULL,
    name character varying(256) NOT NULL,
    description text DEFAULT ''::text NOT NULL,
    base_url character varying(2048) DEFAULT ''::character varying NOT NULL,
    api_key_env character varying(128) DEFAULT ''::character varying NOT NULL,
    credential_version text DEFAULT '' NOT NULL,
    credential_ciphertext text DEFAULT '' NOT NULL,
    credential_mask text DEFAULT '' NOT NULL,
    credential_fingerprint text DEFAULT '' NOT NULL,
    CHECK ((credential_version='' AND credential_ciphertext='' AND credential_mask='' AND credential_fingerprint='')
        OR (credential_version<>'' AND credential_ciphertext<>'' AND credential_mask<>'' AND credential_fingerprint<>'' AND api_key_env='')),
    outbound jsonb DEFAULT '{}'::jsonb NOT NULL,
    create_time timestamp with time zone DEFAULT statement_timestamp() NOT NULL,
    last_update_time timestamp with time zone DEFAULT statement_timestamp() NOT NULL,
    deleted boolean DEFAULT false NOT NULL,
    CONSTRAINT catalog_provider_outbound_check CHECK ((jsonb_typeof(outbound) = 'object'::text))
);

COMMENT ON COLUMN catalog_provider.outbound IS '未覆盖时 Protocol 沿用本地出站配置，目录快照只分发显式的覆盖对象。';

CREATE TABLE catalog_publication (
    public_model character varying(256) NOT NULL,
    model_id character varying(256) NOT NULL,
    active boolean NOT NULL,
    guest_visible boolean DEFAULT false NOT NULL,
    guest_price_mode text DEFAULT 'NONE'::text NOT NULL,
    group_ids text[] DEFAULT '{}'::text[] NOT NULL,
    contract_tags text[] DEFAULT '{}'::text[] NOT NULL,
    request_profiles text DEFAULT '{}'::text NOT NULL,
    api_endpoints text DEFAULT '{}'::text NOT NULL,
    create_time timestamp with time zone DEFAULT statement_timestamp() NOT NULL,
    last_update_time timestamp with time zone DEFAULT statement_timestamp() NOT NULL,
    deleted boolean DEFAULT false NOT NULL,
    CONSTRAINT catalog_publication_guest_price_mode_check CHECK ((guest_price_mode = ANY (ARRAY['NONE'::text, 'MIN'::text, 'AVG'::text, 'MAX'::text])))
);

CREATE TABLE catalog_publication_endpoint (
    public_model character varying(256) NOT NULL,
    endpoint_id character varying(256) NOT NULL,
    model_id character varying(256) NOT NULL,
    public_quote boolean NOT NULL,
    route_order integer DEFAULT 0 NOT NULL,
    create_time timestamp with time zone DEFAULT statement_timestamp() NOT NULL,
    last_update_time timestamp with time zone DEFAULT statement_timestamp() NOT NULL,
    deleted boolean DEFAULT false NOT NULL,
    CONSTRAINT catalog_publication_endpoint_route_order_check CHECK ((route_order >= 0))
);

CREATE TABLE catalog_vendor (
    id character varying(256) NOT NULL,
    name character varying(256) NOT NULL,
    description text DEFAULT ''::text NOT NULL,
    logo_url text DEFAULT ''::text NOT NULL,
    create_time timestamp with time zone DEFAULT statement_timestamp() NOT NULL,
    last_update_time timestamp with time zone DEFAULT statement_timestamp() NOT NULL,
    deleted boolean DEFAULT false NOT NULL
);

CREATE TABLE pricing_group (
    id text NOT NULL,
    create_time timestamp with time zone DEFAULT statement_timestamp() NOT NULL,
    last_update_time timestamp with time zone DEFAULT statement_timestamp() NOT NULL,
    deleted boolean DEFAULT false NOT NULL,
    CONSTRAINT pricing_group_id_check CHECK ((id <> ''::text))
);

CREATE TABLE pricing_team_terms (
    version_id uuid NOT NULL,
    team_id uuid NOT NULL,
    effective_at timestamp with time zone NOT NULL,
    group_id text DEFAULT ''::text NOT NULL,
    tags text[] NOT NULL,
    create_time timestamp with time zone DEFAULT statement_timestamp() NOT NULL,
    last_update_time timestamp with time zone DEFAULT statement_timestamp() NOT NULL,
    deleted boolean DEFAULT false NOT NULL
);

COMMENT ON COLUMN pricing_team_terms.group_id IS '签约团队可只用标签，未分组的合同不引用虚构的客户组。';

CREATE TABLE catalog_prepaid_batch_grant (
    team_id uuid NOT NULL,
    public_model character varying(256) NOT NULL,
    endpoint_id character varying(256) NOT NULL,
    create_time timestamp with time zone DEFAULT statement_timestamp() NOT NULL,
    last_update_time timestamp with time zone DEFAULT statement_timestamp() NOT NULL,
    deleted boolean DEFAULT false NOT NULL
);

-- The previous primary key included soft-deleted pairs. Guard the same invariant in the array.
CREATE FUNCTION catalog_prompt_keys_unique(items jsonb) RETURNS boolean
    LANGUAGE sql IMMUTABLE STRICT PARALLEL SAFE AS $keys$
    SELECT count(*) = count(DISTINCT (p->>'scope', p->>'target'))
        AND coalesce(bool_and((jsonb_typeof(p->'scope')='string' AND length(p->>'scope')<=16
            AND jsonb_typeof(p->'target')='string' AND length(p->>'target')<=256
            AND jsonb_typeof(p->'prefix')='string' AND (p->>'version')::uuid IS NOT NULL) IS TRUE),true)
    FROM jsonb_array_elements(items) p
$keys$;

CREATE TABLE catalog_global_policy (
    id integer NOT NULL,
    revision bigint NOT NULL,
    task_retry_rules jsonb DEFAULT '[{"status":429,"maxRetries":2}]'::jsonb NOT NULL,
    chat_failover jsonb DEFAULT '{"defaultStatuses":[],"endpointStatuses":{}}'::jsonb NOT NULL,
    outbound_security jsonb DEFAULT '{"defaultUserAgent": "", "hideProviderInErrors": false, "passthroughAnthropicBeta": true, "extraBlockedUpstreamHeaders": []}'::jsonb NOT NULL,
    create_time timestamp with time zone DEFAULT statement_timestamp() NOT NULL,
    last_update_time timestamp with time zone DEFAULT statement_timestamp() NOT NULL,
    deleted boolean DEFAULT false NOT NULL,
    system_prompt_prefixes jsonb DEFAULT '[]'::jsonb NOT NULL CHECK (jsonb_typeof(system_prompt_prefixes)='array' AND catalog_prompt_keys_unique(system_prompt_prefixes)),
    CONSTRAINT catalog_global_policy_id_check CHECK ((id = 1))
);

COMMENT ON COLUMN catalog_global_policy.system_prompt_prefixes IS '按 scope 与 target 唯一，保留前缀版本、创建时间、更新时间和逻辑删除标记。';

CREATE TABLE customer_concurrency_lease (
    lease_id uuid NOT NULL,
    operation_id uuid NOT NULL,
    rule_id uuid NOT NULL,
    revision bigint NOT NULL,
    granted integer NOT NULL,
    remaining integer NOT NULL,
    reusable boolean NOT NULL,
    sampled_in_flight integer DEFAULT '-1'::integer NOT NULL,
    sampled_at timestamp with time zone DEFAULT '1970-01-01 00:00:00+00'::timestamp with time zone NOT NULL,
    available_until_ms bigint NOT NULL,
    operation_expires_at_ms bigint NOT NULL,
    create_time timestamp with time zone DEFAULT statement_timestamp() NOT NULL,
    last_update_time timestamp with time zone DEFAULT statement_timestamp() NOT NULL,
    deleted boolean DEFAULT false NOT NULL,
    pod_id character varying(256) NOT NULL,
    deadline_ms bigint NOT NULL,
    expires_at_ms bigint NOT NULL,
    CONSTRAINT customer_concurrency_lease_check CHECK (((remaining >= 0) AND (remaining <= granted))),
    CONSTRAINT customer_concurrency_lease_check1 CHECK (((available_until_ms <= expires_at_ms) AND (reusable = (available_until_ms > 0)))),
    CONSTRAINT customer_concurrency_lease_granted_check CHECK ((granted > 0)),
    CONSTRAINT customer_concurrency_lease_operation_expiry_check CHECK ((operation_expires_at_ms >= expires_at_ms AND operation_expires_at_ms >= deadline_ms)),
    CONSTRAINT customer_concurrency_lease_sampled_in_flight_check CHECK (((sampled_in_flight = '-1'::integer) OR ((sampled_in_flight >= 0) AND (sampled_in_flight <= granted))))
) PARTITION BY RANGE (operation_expires_at_ms);

CREATE TABLE customer_concurrency_lease_open PARTITION OF customer_concurrency_lease
    FOR VALUES FROM (9223372036854775807) TO (MAXVALUE);

COMMENT ON COLUMN customer_concurrency_lease.sampled_in_flight IS '-1 表示本 Pod 尚未上报采样，0 表示已上报空闲。';

COMMENT ON COLUMN customer_concurrency_lease.sampled_at IS '未收到 Pod 在途采样时没有采样时刻。';

COMMENT ON COLUMN customer_concurrency_lease.operation_expires_at_ms IS '同一次领取按最长租约到期日一起回收。每条规则按自己的 expires_at_ms 释放名额。';

CREATE TABLE customer_concurrency_limit (
    rule_id uuid NOT NULL,
    revision bigint DEFAULT 1 NOT NULL,
    scope text NOT NULL,
    team_id uuid NOT NULL,
    target character varying(256) NOT NULL,
    max_concurrent integer NOT NULL,
    preallocate_percent integer DEFAULT 0 NOT NULL,
    batch_size integer DEFAULT 5 NOT NULL,
    create_time timestamp with time zone DEFAULT statement_timestamp() NOT NULL,
    last_update_time timestamp with time zone DEFAULT statement_timestamp() NOT NULL,
    deleted boolean DEFAULT false NOT NULL,
    CONSTRAINT customer_concurrency_limit_batch_size_check CHECK ((batch_size > 0)),
    CONSTRAINT customer_concurrency_limit_check CHECK (((scope = 'team'::text) = ((target)::text = ''::text))),
    CONSTRAINT customer_concurrency_limit_max_concurrent_check CHECK ((max_concurrent >= 0)),
    CONSTRAINT customer_concurrency_limit_preallocate_percent_check CHECK (((preallocate_percent >= 0) AND (preallocate_percent <= 100))),
    CONSTRAINT customer_concurrency_limit_revision_check CHECK ((revision > 0)),
    CONSTRAINT customer_concurrency_limit_scope_check CHECK ((scope = ANY (ARRAY['team'::text, 'api_key'::text, 'public_model'::text, 'endpoint'::text])))
);

CREATE TABLE inbox_campaign (
    id uuid NOT NULL,
    event_key text DEFAULT ''::text NOT NULL,
    target_scope text NOT NULL,
    target_label text NOT NULL,
    category text NOT NULL,
    title text NOT NULL,
    content text NOT NULL,
    create_time timestamp with time zone DEFAULT statement_timestamp() NOT NULL,
    last_update_time timestamp with time zone DEFAULT statement_timestamp() NOT NULL,
    deleted boolean DEFAULT false NOT NULL,
    CONSTRAINT inbox_campaign_category_check CHECK ((category = ANY (ARRAY['billing'::text, 'ops'::text, 'release'::text])))
);

COMMENT ON COLUMN inbox_campaign.event_key IS '自动通知凭事件键去重，手工发布允许多条无事件键的活动。';

CREATE TABLE inbox_recipient (
    campaign_id uuid NOT NULL,
    user_id uuid NOT NULL,
    read_at timestamp with time zone DEFAULT '1970-01-01 00:00:00+00'::timestamp with time zone NOT NULL,
    create_time timestamp with time zone DEFAULT statement_timestamp() NOT NULL,
    last_update_time timestamp with time zone DEFAULT statement_timestamp() NOT NULL,
    deleted boolean DEFAULT false NOT NULL
);

COMMENT ON COLUMN inbox_recipient.read_at IS 'UTC epoch 为未读，第一次阅读写入实际时间，重复阅读保留原时间。';

CREATE TABLE batch_file (
    endpoint_id text NOT NULL,
    file_id text NOT NULL,
    sha256 text NOT NULL,
    provider_id text NOT NULL,
    outbound_model text NOT NULL,
    row_count integer NOT NULL,
    create_time timestamp with time zone DEFAULT statement_timestamp() NOT NULL,
    last_update_time timestamp with time zone DEFAULT statement_timestamp() NOT NULL,
    deleted boolean DEFAULT false NOT NULL,
    CONSTRAINT batch_file_row_count_check CHECK ((row_count > 0))
);

CREATE TABLE batch_file_row (
    endpoint_id text NOT NULL,
    file_id text NOT NULL,
    custom_hash text NOT NULL,
    input_bound bigint NOT NULL,
    output_bound bigint NOT NULL,
    create_time timestamp with time zone DEFAULT statement_timestamp() NOT NULL,
    last_update_time timestamp with time zone DEFAULT statement_timestamp() NOT NULL,
    deleted boolean DEFAULT false NOT NULL
);

CREATE TABLE media_batch (
    accounting_mode text DEFAULT 'full' NOT NULL CHECK (accounting_mode IN ('full','usage-only','off')),
    id uuid NOT NULL,
    team_id uuid NOT NULL,
    api_key_id uuid NOT NULL,
    idempotency_key character varying(128) NOT NULL,
    fingerprint character(64) NOT NULL,
    create_time timestamp with time zone DEFAULT statement_timestamp() NOT NULL,
    last_update_time timestamp with time zone DEFAULT statement_timestamp() NOT NULL,
    deleted boolean DEFAULT false NOT NULL
);

CREATE TABLE media_batch_item (
    provider_receipt jsonb DEFAULT '{}'::jsonb NOT NULL,
    request_id uuid NOT NULL,
    attempt_id uuid NOT NULL,
    batch_id uuid NOT NULL,
    "position" integer NOT NULL,
    custom_id character varying(128) NOT NULL,
    api text DEFAULT ''::text NOT NULL,
    public_model text DEFAULT ''::text NOT NULL,
    endpoint_id text DEFAULT ''::text NOT NULL,
    task_path text DEFAULT ''::text NOT NULL,
    body jsonb DEFAULT '{}'::jsonb NOT NULL,
    state text NOT NULL,
    started_at timestamp with time zone DEFAULT '1970-01-01 00:00:00+00'::timestamp with time zone NOT NULL,
    expires_at timestamp with time zone DEFAULT '1970-01-01 00:00:00+00'::timestamp with time zone NOT NULL,
    http_status integer DEFAULT '-1'::integer NOT NULL,
    error text DEFAULT ''::text NOT NULL,
    result jsonb DEFAULT '{}'::jsonb NOT NULL,
    create_time timestamp with time zone DEFAULT statement_timestamp() NOT NULL,
    last_update_time timestamp with time zone DEFAULT statement_timestamp() NOT NULL,
    deleted boolean DEFAULT false NOT NULL,
    CONSTRAINT media_batch_item_http_status_check CHECK (((http_status = '-1'::integer) OR ((http_status >= 100) AND (http_status <= 599)))),
    queue_deadline timestamptz DEFAULT (now()+interval '1 hour') NOT NULL,
    reviewed_at timestamptz DEFAULT TIMESTAMPTZ 'epoch' NOT NULL,
    CONSTRAINT media_batch_item_state_check CHECK (state IN ('queued','claimed','executing','accepted','succeeded','failed','review'))
);

COMMENT ON COLUMN media_batch_item.api IS '上传即被拒绝的行可能无法解析协议、模型或候选渠道。';

COMMENT ON COLUMN media_batch_item.public_model IS '上传即被拒绝的行可能无法解析协议、模型或候选渠道。';

COMMENT ON COLUMN media_batch_item.endpoint_id IS '上传即被拒绝的行可能无法解析协议、模型或候选渠道。';

COMMENT ON COLUMN media_batch_item.task_path IS '同步条目没有异步任务路径。请求或结果只在相应阶段存在，回收原正文后仍要保留行状态。';

COMMENT ON COLUMN media_batch_item.body IS '同步条目没有异步任务路径。请求或结果只在相应阶段存在，回收原正文后仍要保留行状态。';

COMMENT ON COLUMN media_batch_item.started_at IS '入队后尚未运行时没有开始时间或执行租期。';

COMMENT ON COLUMN media_batch_item.expires_at IS '入队后尚未运行时没有开始时间或执行租期。';

COMMENT ON COLUMN media_batch_item.http_status IS '-1 表示批条目尚无 HTTP 结果。';

COMMENT ON COLUMN media_batch_item.result IS '同步条目没有异步任务路径。请求或结果只在相应阶段存在，回收原正文后仍要保留行状态。';

-- Four separately versioned rows keep unrelated configuration writes independent.
CREATE TABLE system_config (
    config_key varchar(64) PRIMARY KEY CHECK (config_key IN ('site','turnstile','referral_policy','checkin_policy','credential_keys')),
    value jsonb DEFAULT '{}'::jsonb NOT NULL CHECK (jsonb_typeof(value)='object'),
    create_time timestamptz DEFAULT statement_timestamp() NOT NULL,
    last_update_time timestamptz DEFAULT statement_timestamp() NOT NULL,
    deleted boolean DEFAULT false NOT NULL,
    CONSTRAINT system_config_site CHECK (config_key <> 'site' OR (
        length(value->>'baseUrl') BETWEEN 1 AND 2048 AND length(value->>'siteName') BETWEEN 1 AND 120
        AND length(value->>'siteSubtitle') <= 240 AND length(value->>'footerText') <= 1000
        AND length(value->>'logoUrl') <= 2048 AND length(value->>'faviconUrl') <= 2048
        AND length(value->>'termsUrl') <= 2048 AND length(value->>'privacyUrl') <= 2048 AND length(value->>'supportUrl') <= 2048
        AND (value->>'probeKey')::uuid IS NOT NULL AND jsonb_typeof(value->'additionalKeyHeaders')='array'
        AND jsonb_typeof(value->'defaultPersonalModels')='array' AND jsonb_typeof(value->'externalDashboards')='array'
    ) IS TRUE),
    CONSTRAINT system_config_turnstile CHECK (config_key <> 'turnstile' OR (
        length(value->>'siteKey') <= 256 AND jsonb_typeof(value->'allowedHostnames')='array'
        AND jsonb_typeof(value->'enabled')='boolean' AND jsonb_typeof(value->'protectSignup')='boolean'
        AND jsonb_typeof(value->'protectCheckin')='boolean' AND jsonb_typeof(value->'protectPasswordReset')='boolean'
        AND jsonb_typeof(value->'secretVersion')='string' AND jsonb_typeof(value->'secretCiphertext')='string'
        AND jsonb_typeof(value->'secretMask')='string' AND jsonb_typeof(value->'secretKeyCheck')='string'
    ) IS TRUE),
    CONSTRAINT system_config_referral CHECK (config_key <> 'referral_policy' OR (
        jsonb_typeof(value->'enabled')='boolean' AND value->>'mode' IN ('first_recharge','every_recharge')
        AND jsonb_typeof(value->'rate')='number' AND (value->>'rate')::numeric BETWEEN 0 AND 1
        AND jsonb_typeof(value->'perOrderCap')='number'
        AND ((value->>'perOrderCap')::numeric = -1 OR (value->>'perOrderCap')::numeric >= 0)
        AND jsonb_typeof(value->'lifetimeCap')='number'
        AND ((value->>'lifetimeCap')::numeric = -1 OR (value->>'lifetimeCap')::numeric >= 0)
    ) IS TRUE),
    CONSTRAINT system_config_checkin CHECK (config_key <> 'checkin_policy' OR (
        jsonb_typeof(value->'enabled')='boolean' AND length(value->>'currency') <= 3
        AND jsonb_typeof(value->'minAmount')='number' AND (value->>'minAmount')::numeric > 0
        AND jsonb_typeof(value->'maxAmount')='number' AND (value->>'maxAmount')::numeric >= (value->>'minAmount')::numeric
    ) IS TRUE)
);

COMMENT ON TABLE system_config IS '站点、验证、返佣、签到和主密钥登记独立保存。credential_keys 按版本保留首次登记的 HMAC 校验值。';

CREATE TABLE operator_account (
    user_id uuid NOT NULL,
    login character varying(80) NOT NULL,
    password_hash text NOT NULL,
    display_name varchar(120) DEFAULT '' NOT NULL,
    local_password_enabled boolean DEFAULT true NOT NULL,
    permissions text[] DEFAULT '{}'::text[] NOT NULL,
    enabled boolean DEFAULT true NOT NULL,
    must_change_password boolean DEFAULT true NOT NULL,
    session_epoch bigint DEFAULT 1 NOT NULL,
    create_time timestamp with time zone DEFAULT statement_timestamp() NOT NULL,
    last_update_time timestamp with time zone DEFAULT statement_timestamp() NOT NULL,
    deleted boolean DEFAULT false NOT NULL
);

CREATE TABLE operator_audit (
    id bigint NOT NULL,
    user_id uuid DEFAULT '00000000-0000-0000-0000-000000000000' NOT NULL,
    login varchar(254) DEFAULT '' NOT NULL,
    actor_type text NOT NULL,
    team_id uuid DEFAULT '00000000-0000-0000-0000-000000000000' NOT NULL,
    action varchar(80) DEFAULT '' NOT NULL,
    target_type varchar(64) DEFAULT '' NOT NULL,
    target_id text DEFAULT '' NOT NULL,
    source_ip varchar(45) DEFAULT '' NOT NULL,
    summary jsonb DEFAULT '{}' NOT NULL CHECK (jsonb_typeof(summary)='object'),
    request_id character varying(128) DEFAULT ''::character varying NOT NULL,
    method text NOT NULL,
    route text NOT NULL,
    target text DEFAULT ''::text NOT NULL,
    http_status integer DEFAULT '-1'::integer NOT NULL,
    create_time timestamp with time zone DEFAULT statement_timestamp() NOT NULL,
    last_update_time timestamp with time zone DEFAULT statement_timestamp() NOT NULL,
    deleted boolean DEFAULT false NOT NULL,
    CONSTRAINT operator_audit_actor_type_check CHECK (actor_type IN ('operator','portal_user','sync_job','system')),
    CONSTRAINT operator_audit_http_status_check CHECK (((http_status = '-1'::integer) OR ((http_status >= 100) AND (http_status <= 599))))
) PARTITION BY RANGE (create_time);

COMMENT ON COLUMN operator_audit.http_status IS '-1 表示尚未记录本次操作的最终 HTTP 状态。';

ALTER TABLE operator_audit ALTER COLUMN id ADD GENERATED ALWAYS AS IDENTITY (
    SEQUENCE NAME operator_audit_id_seq
    START WITH 1
    INCREMENT BY 1
    NO MINVALUE
    NO MAXVALUE
    CACHE 1
);

CREATE TABLE operator_system_state (
    singleton boolean NOT NULL,
    initialized boolean DEFAULT false NOT NULL,
    user_id uuid NOT NULL,
    diagnostic_team_id uuid NOT NULL,
    create_time timestamp with time zone DEFAULT statement_timestamp() NOT NULL,
    last_update_time timestamp with time zone DEFAULT statement_timestamp() NOT NULL,
    deleted boolean DEFAULT false NOT NULL,
    CONSTRAINT operator_system_state_singleton_check CHECK (singleton)
);

CREATE TABLE operator_session (
    digest character(64) NOT NULL,
    user_id uuid NOT NULL,
    session_epoch bigint NOT NULL,
    expires_at timestamp with time zone NOT NULL,
    create_time timestamp with time zone DEFAULT statement_timestamp() NOT NULL,
    last_update_time timestamp with time zone DEFAULT statement_timestamp() NOT NULL,
    deleted boolean DEFAULT false NOT NULL
);

CREATE TABLE pricing_card (
    id text NOT NULL,
    create_time timestamp with time zone DEFAULT statement_timestamp() NOT NULL,
    last_update_time timestamp with time zone DEFAULT statement_timestamp() NOT NULL,
    deleted boolean DEFAULT false NOT NULL,
    CONSTRAINT pricing_card_id_check CHECK ((id <> ''::text))
);

CREATE TABLE pricing_card_version (
    version_id uuid NOT NULL,
    card_id text NOT NULL,
    effective_at timestamp with time zone NOT NULL,
    currency character varying(3) NOT NULL,
    cache_hit numeric DEFAULT '-1'::integer NOT NULL,
    cache_miss numeric DEFAULT '-1'::integer NOT NULL,
    cache_write numeric DEFAULT '-1'::integer NOT NULL,
    cache_write_1h numeric DEFAULT '-1'::integer NOT NULL,
    output numeric DEFAULT '-1'::integer NOT NULL,
    native_rates jsonb DEFAULT '{}'::jsonb NOT NULL,
    multiplier numeric NOT NULL,
    create_time timestamp with time zone DEFAULT statement_timestamp() NOT NULL,
    last_update_time timestamp with time zone DEFAULT statement_timestamp() NOT NULL,
    deleted boolean DEFAULT false NOT NULL,
    CONSTRAINT pricing_card_version_cache_hit_check CHECK (((cache_hit = ('-1'::integer)::numeric) OR ((cache_hit >= (0)::numeric) AND (cache_hit < 'Infinity'::numeric)))),
    CONSTRAINT pricing_card_version_cache_miss_check CHECK (((cache_miss = ('-1'::integer)::numeric) OR ((cache_miss >= (0)::numeric) AND (cache_miss < 'Infinity'::numeric)))),
    CONSTRAINT pricing_card_version_cache_write_1h_check CHECK (((cache_write_1h = ('-1'::integer)::numeric) OR ((cache_write_1h >= (0)::numeric) AND (cache_write_1h < 'Infinity'::numeric)))),
    CONSTRAINT pricing_card_version_cache_write_check CHECK (((cache_write = ('-1'::integer)::numeric) OR ((cache_write >= (0)::numeric) AND (cache_write < 'Infinity'::numeric)))),
    CONSTRAINT pricing_card_version_multiplier_check CHECK ((multiplier >= (0)::numeric)),
    CONSTRAINT pricing_card_version_native_rates_check CHECK (((jsonb_typeof(native_rates) = 'object'::text) AND (NOT (native_rates @? '$.*?(@.type() != "number" || @ < 0)'::jsonpath)))),
    CONSTRAINT pricing_card_version_output_check CHECK (((output = ('-1'::integer)::numeric) OR ((output >= (0)::numeric) AND (output < 'Infinity'::numeric))))
);

COMMENT ON COLUMN pricing_card_version.cache_hit IS '-1 表示该版未配置此单价，0 表示免费。';

COMMENT ON COLUMN pricing_card_version.cache_miss IS '-1 表示该版未配置此单价，0 表示免费。';

COMMENT ON COLUMN pricing_card_version.cache_write IS '-1 表示该版未配置此单价，0 表示免费。';

COMMENT ON COLUMN pricing_card_version.cache_write_1h IS '-1 表示该版未配置此单价，0 表示免费。';

COMMENT ON COLUMN pricing_card_version.output IS '-1 表示该版未配置此单价，0 表示免费。';

CREATE TABLE pricing_endpoint_version (
    version_id uuid NOT NULL,
    endpoint_id character varying(256) NOT NULL,
    purpose text NOT NULL,
    effective_at timestamp with time zone NOT NULL,
    mode text NOT NULL,
    card_id text DEFAULT ''::text NOT NULL,
    currency character varying(3) DEFAULT ''::character varying NOT NULL,
    multiplier numeric NOT NULL,
    create_time timestamp with time zone DEFAULT statement_timestamp() NOT NULL,
    last_update_time timestamp with time zone DEFAULT statement_timestamp() NOT NULL,
    deleted boolean DEFAULT false NOT NULL,
    CONSTRAINT pricing_endpoint_version_check CHECK ((((mode = 'CARD'::text) AND (card_id <> ''::text) AND ((currency)::text = ''::text) AND (multiplier = (1)::numeric)) OR ((mode = 'COST_PLUS'::text) AND (purpose = 'SALE'::text) AND (card_id = ''::text) AND ((currency)::text <> ''::text)))),
    CONSTRAINT pricing_endpoint_version_mode_check CHECK ((mode = ANY (ARRAY['CARD'::text, 'COST_PLUS'::text]))),
    CONSTRAINT pricing_endpoint_version_multiplier_check CHECK ((multiplier >= (0)::numeric)),
    CONSTRAINT pricing_endpoint_version_purpose_check CHECK ((purpose = ANY (ARRAY['PURCHASE'::text, 'SALE'::text])))
);

COMMENT ON COLUMN pricing_endpoint_version.card_id IS '价卡模式要求卡 ID，成本加成模式需要币种。CHECK 约束二者互斥。';

COMMENT ON COLUMN pricing_endpoint_version.currency IS '价卡模式要求卡 ID，成本加成模式需要币种。CHECK 约束二者互斥。';

CREATE TABLE pricing_group_version (
    version_id uuid NOT NULL,
    group_id text NOT NULL,
    effective_at timestamp with time zone NOT NULL,
    discount numeric NOT NULL,
    create_time timestamp with time zone DEFAULT statement_timestamp() NOT NULL,
    last_update_time timestamp with time zone DEFAULT statement_timestamp() NOT NULL,
    deleted boolean DEFAULT false NOT NULL,
    CONSTRAINT pricing_group_version_discount_check CHECK (((discount >= (0)::numeric) AND (discount <= (1)::numeric)))
);

CREATE TABLE pricing_policy_version (
    rules jsonb DEFAULT '[]'::jsonb NOT NULL CHECK (jsonb_typeof(rules)='array'),
    version_id uuid NOT NULL,
    public_model character varying(256) NOT NULL,
    effective_at timestamp with time zone NOT NULL,
    guest_mode text NOT NULL,
    guest_card_id text DEFAULT ''::text NOT NULL,
    undelivered_policy text DEFAULT 'WAIVE'::text NOT NULL,
    create_time timestamp with time zone DEFAULT statement_timestamp() NOT NULL,
    last_update_time timestamp with time zone DEFAULT statement_timestamp() NOT NULL,
    deleted boolean DEFAULT false NOT NULL,
    CONSTRAINT pricing_policy_version_check CHECK (((guest_mode = 'FIXED_LIST'::text) = (guest_card_id <> ''::text))),
    CONSTRAINT pricing_policy_version_guest_mode_check CHECK ((guest_mode = ANY (ARRAY['NONE'::text, 'FIXED_LIST'::text, 'ENDPOINT_LIST'::text]))),
    CONSTRAINT pricing_policy_version_undelivered_policy_check CHECK ((undelivered_policy = ANY (ARRAY['WAIVE'::text, 'REVIEW'::text])))
);

COMMENT ON COLUMN pricing_policy_version.guest_card_id IS '采用实际 endpoint 报价时不引用固定的游客刊例价卡。';

CREATE TABLE provider_concurrency (
    provider_concurrency_key text NOT NULL,
    total integer DEFAULT 100 NOT NULL,
    base_percent integer DEFAULT 80 NOT NULL,
    grant_percent integer DEFAULT 1 NOT NULL,
    allocation_round bigint DEFAULT '-1'::integer NOT NULL,
    members text[] DEFAULT '{}'::text[] NOT NULL,
    share_revision bigint DEFAULT 0 NOT NULL,
    base_budget integer DEFAULT 0 NOT NULL,
    mobile_budget integer DEFAULT 0 NOT NULL,
    task_demand_round bigint DEFAULT '-2'::integer NOT NULL,
    draining_base integer DEFAULT 0 NOT NULL,
    base_drain_until_ms bigint DEFAULT 0 NOT NULL,
    create_time timestamp with time zone DEFAULT statement_timestamp() NOT NULL,
    last_update_time timestamp with time zone DEFAULT statement_timestamp() NOT NULL,
    deleted boolean DEFAULT false NOT NULL,
    CONSTRAINT provider_concurrency_base_percent_check CHECK (((base_percent >= 0) AND (base_percent <= 100))),
    CONSTRAINT provider_concurrency_grant_percent_check CHECK (grant_percent BETWEEN 1 AND 100),
    CONSTRAINT provider_concurrency_draining_base_check CHECK ((draining_base >= 0)),
    CONSTRAINT provider_concurrency_provider_concurrency_key_check CHECK ((provider_concurrency_key <> ''::text)),
    CONSTRAINT provider_concurrency_total_check CHECK ((total >= 0))
);

CREATE TABLE provider_concurrency_grant (
    request_id uuid NOT NULL,
    provider_concurrency_key text NOT NULL,
    pod_id text NOT NULL,
    allocation_round bigint NOT NULL,
    granted integer NOT NULL,
    remaining integer NOT NULL,
    granted_at_ms bigint NOT NULL,
    expires_at_ms bigint NOT NULL,
    create_time timestamp with time zone DEFAULT statement_timestamp() NOT NULL,
    last_update_time timestamp with time zone DEFAULT statement_timestamp() NOT NULL,
    deleted boolean DEFAULT false NOT NULL,
    CONSTRAINT provider_concurrency_grant_check CHECK (((remaining >= 0) AND (remaining <= granted))),
    CONSTRAINT provider_concurrency_grant_granted_check CHECK ((granted >= 0))
) PARTITION BY RANGE (allocation_round);

CREATE TABLE provider_concurrency_pod (
    pod_id text NOT NULL,
    heartbeat_day date DEFAULT CURRENT_DATE NOT NULL,
    seen_round bigint NOT NULL,
    in_flight jsonb DEFAULT '{}'::jsonb NOT NULL,
    sampled_at timestamp with time zone DEFAULT '1970-01-01 00:00:00+00'::timestamp with time zone NOT NULL,
    create_time timestamp with time zone DEFAULT statement_timestamp() NOT NULL,
    last_update_time timestamp with time zone DEFAULT statement_timestamp() NOT NULL,
    deleted boolean DEFAULT false NOT NULL,
    CONSTRAINT provider_concurrency_pod_in_flight_check CHECK ((jsonb_typeof(in_flight) = 'object'::text))
) PARTITION BY RANGE (heartbeat_day);

CREATE VIEW provider_concurrency_latest_pod AS
    SELECT DISTINCT ON (pod_id) pod_id,seen_round,in_flight,sampled_at
    FROM provider_concurrency_pod WHERE NOT deleted
    ORDER BY pod_id,seen_round DESC,heartbeat_day DESC;

COMMENT ON COLUMN provider_concurrency_pod.in_flight IS '按并发池统计该 Gateway 正在执行的调用。sampled_at 为 UTC epoch 表示此次心跳没有报数，否则空对象表示已知全部为零。';

COMMENT ON COLUMN provider_concurrency_pod.sampled_at IS '按并发池统计该 Gateway 正在执行的调用。sampled_at 为 UTC epoch 表示此次心跳没有报数，否则空对象表示已知全部为零。';

CREATE SEQUENCE provider_concurrency_version
    START WITH 1
    INCREMENT BY 1
    NO MINVALUE
    NO MAXVALUE
    CACHE 1;

CREATE TABLE recharge_offer (
    id uuid PRIMARY KEY,
    name varchar(120) NOT NULL,
    currency varchar(3) NOT NULL,
    mode text NOT NULL CHECK (mode IN ('fixed','custom')),
    amount numeric NOT NULL CHECK (amount > 0),
    max_amount numeric NOT NULL CHECK (max_amount >= amount),
    bonus_threshold numeric NOT NULL CHECK (bonus_threshold BETWEEN amount AND max_amount),
    bonus_amount numeric DEFAULT 0 NOT NULL CHECK (bonus_amount >= 0),
    creem_product_id varchar(160) DEFAULT '' NOT NULL CHECK (creem_product_id = '' OR mode = 'fixed'),
    sort_order integer DEFAULT 0 NOT NULL,
    enabled boolean DEFAULT false NOT NULL,
    create_time timestamptz DEFAULT statement_timestamp() NOT NULL,
    last_update_time timestamptz DEFAULT statement_timestamp() NOT NULL,
    deleted boolean DEFAULT false NOT NULL,
    CHECK (mode <> 'fixed' OR amount = max_amount)
);

CREATE TABLE billing_wallet_alert (
    team_id uuid PRIMARY KEY,
    enabled boolean DEFAULT false NOT NULL,
    threshold numeric DEFAULT 0 NOT NULL CHECK (threshold >= 0),
    cooldown_minutes integer DEFAULT 1440 NOT NULL CHECK (cooldown_minutes BETWEEN 60 AND 43200),
    notify_email boolean DEFAULT true NOT NULL,
    email_recipients text[] DEFAULT '{}' NOT NULL CHECK (cardinality(email_recipients) <= 16),
    webhook_version text DEFAULT '' NOT NULL,
    webhook_ciphertext text DEFAULT '' NOT NULL,
    webhook_key_check text DEFAULT '' NOT NULL,
    webhook_mask text DEFAULT '' NOT NULL,
    last_notified_at timestamptz DEFAULT 'epoch' NOT NULL,
    last_test_at timestamptz DEFAULT 'epoch' NOT NULL,
    delivery_id uuid DEFAULT '00000000-0000-0000-0000-000000000000' NOT NULL,
    last_delivery_status varchar(16) DEFAULT '' NOT NULL,
    last_delivery_error varchar(120) DEFAULT '' NOT NULL,
    create_time timestamptz DEFAULT statement_timestamp() NOT NULL,
    last_update_time timestamptz DEFAULT statement_timestamp() NOT NULL,
    deleted boolean DEFAULT false NOT NULL,
    CHECK ((webhook_version='')=(webhook_ciphertext='') AND (webhook_version='')=(webhook_key_check=''))
);
CREATE INDEX billing_wallet_alert_due ON billing_wallet_alert(last_notified_at,team_id) WHERE enabled AND NOT deleted;

CREATE TABLE recharge_order (
    id uuid PRIMARY KEY,
    team_id uuid NOT NULL,
    payer_id uuid NOT NULL,
    offer_id uuid NOT NULL,
    channel varchar(16) NOT NULL CHECK (channel IN ('epay','stripe','creem')),
    channel_version bigint NOT NULL,
    checkout_session_id varchar(255) DEFAULT '' NOT NULL,
    creem_product_id varchar(160) DEFAULT '' NOT NULL CHECK ((channel='creem') = (creem_product_id<>'')),
    creem_test_mode boolean DEFAULT false NOT NULL CHECK (NOT creem_test_mode OR channel='creem'),
    provider_paid_minor bigint DEFAULT -1 NOT NULL,
    provider_tax_minor bigint DEFAULT -1 NOT NULL,
    CHECK ((provider_paid_minor=-1 AND provider_tax_minor=-1) OR
           (channel='creem' AND provider_paid_minor>0 AND provider_tax_minor BETWEEN 0 AND provider_paid_minor-1)),
    currency varchar(3) NOT NULL,
    amount numeric NOT NULL CHECK (amount > 0),
    bonus_amount numeric NOT NULL CHECK (bonus_amount >= 0),
    status text DEFAULT 'pending' NOT NULL CHECK (status IN ('pending','paid','failed','expired')),
    provider_trade_no varchar(255) DEFAULT '' NOT NULL,
    expires_at timestamptz NOT NULL,
    paid_at timestamptz DEFAULT 'epoch' NOT NULL,
    create_time timestamptz DEFAULT statement_timestamp() NOT NULL,
    last_update_time timestamptz DEFAULT statement_timestamp() NOT NULL,
    deleted boolean DEFAULT false NOT NULL,
    CHECK ((status='paid') = (paid_at <> timestamptz 'epoch' AND provider_trade_no <> ''))
);
CREATE UNIQUE INDEX recharge_order_trade ON recharge_order(channel,provider_trade_no) WHERE provider_trade_no <> '';
CREATE INDEX recharge_order_team ON recharge_order(team_id,create_time DESC,id DESC) WHERE NOT deleted;
CREATE INDEX recharge_order_latest ON recharge_order(create_time DESC,id DESC) WHERE NOT deleted;
CREATE INDEX recharge_order_expiry ON recharge_order(expires_at,id) WHERE status='pending' AND NOT deleted;

CREATE TABLE referral_profile (
    user_id uuid PRIMARY KEY,
    code varchar(32) DEFAULT replace(gateway_uuid_v7()::text,'-','') NOT NULL UNIQUE,
    inviter_id uuid DEFAULT '00000000-0000-0000-0000-000000000000' NOT NULL CHECK (inviter_id <> user_id),
    personal_team_id uuid DEFAULT '00000000-0000-0000-0000-000000000000' NOT NULL,
    paid_orders bigint DEFAULT 0 NOT NULL CHECK (paid_orders >= 0),
    create_time timestamptz DEFAULT statement_timestamp() NOT NULL,
    last_update_time timestamptz DEFAULT statement_timestamp() NOT NULL,
    deleted boolean DEFAULT false NOT NULL
);
CREATE UNIQUE INDEX referral_personal_team ON referral_profile(personal_team_id)
    WHERE personal_team_id <> '00000000-0000-0000-0000-000000000000';
CREATE INDEX referral_invitees ON referral_profile(inviter_id) WHERE NOT deleted;

CREATE TABLE checkin_record (
    user_id uuid NOT NULL,
    checkin_day date NOT NULL,
    team_id uuid NOT NULL,
    reference uuid NOT NULL,
    currency varchar(3) NOT NULL,
    amount numeric NOT NULL CHECK (amount > 0),
    streak integer NOT NULL CHECK (streak > 0),
    create_time timestamptz DEFAULT statement_timestamp() NOT NULL,
    last_update_time timestamptz DEFAULT statement_timestamp() NOT NULL,
    deleted boolean DEFAULT false NOT NULL,
    PRIMARY KEY (user_id,checkin_day)
);

CREATE TABLE referral_earnings (
    inviter_id uuid NOT NULL,
    currency varchar(3) NOT NULL,
    credited numeric DEFAULT 0 NOT NULL CHECK (credited >= 0),
    create_time timestamptz DEFAULT statement_timestamp() NOT NULL,
    last_update_time timestamptz DEFAULT statement_timestamp() NOT NULL,
    deleted boolean DEFAULT false NOT NULL,
    PRIMARY KEY(inviter_id,currency)
);

CREATE TABLE referral_reward (
    order_id uuid PRIMARY KEY,
    inviter_id uuid NOT NULL,
    invitee_id uuid NOT NULL,
    team_id uuid DEFAULT '00000000-0000-0000-0000-000000000000' NOT NULL,
    currency varchar(3) NOT NULL,
    amount numeric NOT NULL CHECK (amount >= 0),
    status text NOT NULL CHECK (status IN ('credited','skipped')),
    reason varchar(80) DEFAULT '' NOT NULL,
    create_time timestamptz DEFAULT statement_timestamp() NOT NULL,
    last_update_time timestamptz DEFAULT statement_timestamp() NOT NULL,
    deleted boolean DEFAULT false NOT NULL
);
CREATE INDEX referral_reward_by_inviter ON referral_reward(inviter_id,create_time DESC,order_id DESC) WHERE NOT deleted;
CREATE INDEX referral_reward_latest ON referral_reward(create_time DESC,order_id DESC) WHERE NOT deleted;

CREATE TABLE redemption_code (
    id uuid NOT NULL,
    code text NOT NULL,
    label text NOT NULL,
    amount numeric NOT NULL,
    currency character varying(3) NOT NULL,
    expires_at timestamp with time zone DEFAULT '1970-01-01 00:00:00+00'::timestamp with time zone NOT NULL,
    revoked_at timestamp with time zone DEFAULT '1970-01-01 00:00:00+00'::timestamp with time zone NOT NULL,
    redeemed_at timestamp with time zone DEFAULT '1970-01-01 00:00:00+00'::timestamp with time zone NOT NULL,
    redeemed_team uuid DEFAULT '00000000-0000-0000-0000-000000000000'::uuid NOT NULL,
    redeemed_user uuid DEFAULT '00000000-0000-0000-0000-000000000000'::uuid NOT NULL,
    create_time timestamp with time zone DEFAULT statement_timestamp() NOT NULL,
    last_update_time timestamp with time zone DEFAULT statement_timestamp() NOT NULL,
    deleted boolean DEFAULT false NOT NULL,
    CONSTRAINT redemption_code_amount_check CHECK ((amount > (0)::numeric)),
    CONSTRAINT redemption_code_check CHECK ((((redeemed_at = '1970-01-01 00:00:00+00'::timestamp with time zone) = (redeemed_team = '00000000-0000-0000-0000-000000000000'::uuid)) AND ((redeemed_at = '1970-01-01 00:00:00+00'::timestamp with time zone) = (redeemed_user = '00000000-0000-0000-0000-000000000000'::uuid)) AND ((revoked_at = '1970-01-01 00:00:00+00'::timestamp with time zone) OR (redeemed_at = '1970-01-01 00:00:00+00'::timestamp with time zone))))
);

COMMENT ON COLUMN redemption_code.expires_at IS '永久有效的码没有到期日。未撤销、未核销的码没有相应时间或入账团队和操作人。';

COMMENT ON COLUMN redemption_code.revoked_at IS '永久有效的码没有到期日。未撤销、未核销的码没有相应时间或入账团队和操作人。';

COMMENT ON COLUMN redemption_code.redeemed_at IS '永久有效的码没有到期日。未撤销、未核销的码没有相应时间或入账团队和操作人。';

COMMENT ON COLUMN redemption_code.redeemed_team IS '永久有效的码没有到期日。未撤销、未核销的码没有相应时间或入账团队和操作人。';

COMMENT ON COLUMN redemption_code.redeemed_user IS '未兑换时为全零 UUID。兑换成功时记录通过团队成员校验的门户用户。';

CREATE TABLE report_archive (
    id uuid NOT NULL,
    cursor_id bigint NOT NULL,
    request_id text NOT NULL,
    attempt_id text NOT NULL,
    team_id uuid NOT NULL,
    user_id uuid NOT NULL,
    key_id uuid NOT NULL,
    api text NOT NULL,
    kind text NOT NULL,
    content_type text DEFAULT ''::text NOT NULL,
    filename text DEFAULT ''::text NOT NULL,
    frame bigint DEFAULT '-1'::integer NOT NULL,
    occurred_at timestamp with time zone NOT NULL,
    create_time timestamp with time zone DEFAULT statement_timestamp() NOT NULL,
    last_update_time timestamp with time zone DEFAULT statement_timestamp() NOT NULL,
    deleted boolean DEFAULT false NOT NULL,
    CONSTRAINT report_archive_frame_check CHECK ((frame >= '-1'::integer))
) PARTITION BY RANGE (create_time);

COMMENT ON COLUMN report_archive.content_type IS '未指定 MIME 或文件名存空串，重放核对相同的归档头。';

COMMENT ON COLUMN report_archive.filename IS '未指定 MIME 或文件名存空串，重放核对相同的归档头。';

COMMENT ON COLUMN report_archive.frame IS '-1 表示此归档没有实时帧号，第一帧可编号为 0。';

ALTER TABLE report_archive ALTER COLUMN cursor_id ADD GENERATED ALWAYS AS IDENTITY (
    SEQUENCE NAME report_archive_cursor_id_seq
    START WITH 1
    INCREMENT BY 1
    NO MINVALUE
    NO MAXVALUE
    CACHE 1
);

CREATE TABLE report_archive_piece (
    archive_id uuid NOT NULL,
    archived_at timestamp with time zone NOT NULL,
    piece bigint NOT NULL,
    body bytea DEFAULT '\x'::bytea NOT NULL,
    elastic_id text DEFAULT ''::text NOT NULL,
    bytes integer NOT NULL,
    digest bytea NOT NULL,
    complete boolean NOT NULL,
    create_time timestamp with time zone DEFAULT statement_timestamp() NOT NULL,
    last_update_time timestamp with time zone DEFAULT statement_timestamp() NOT NULL,
    deleted boolean DEFAULT false NOT NULL,
    CONSTRAINT report_archive_piece_bytes_check CHECK (((bytes >= 0) AND (bytes <= 196608))),
    CONSTRAINT report_archive_piece_check CHECK ((((elastic_id = ''::text) AND (bytes = octet_length(body))) OR ((elastic_id <> ''::text) AND (octet_length(body) = 0)))),
    CONSTRAINT report_archive_piece_piece_check CHECK ((piece >= 0))
) PARTITION BY RANGE (archived_at);

COMMENT ON COLUMN report_archive_piece.archived_at IS '归档首次进入 Control 的时间，所有分片沿用清单的 create_time。';

COMMENT ON COLUMN report_archive_piece.body IS '空 elastic_id 表示本地字节，允许真实零字节。非空 ID 指向 ES，此时 PG 正文长度必须为零。';

COMMENT ON COLUMN report_archive_piece.elastic_id IS '空 elastic_id 表示本地字节，允许真实零字节。非空 ID 指向 ES，此时 PG 正文长度必须为零。';

CREATE TABLE report_batch (
    source_id bigint NOT NULL,
    start_offset bigint NOT NULL,
    end_offset bigint NOT NULL,
    sha256 bytea NOT NULL,
    complete_events integer NOT NULL,
    expired_events integer NOT NULL,
    accepted_at timestamp with time zone DEFAULT now() NOT NULL,
    create_time timestamp with time zone DEFAULT statement_timestamp() NOT NULL,
    last_update_time timestamp with time zone DEFAULT statement_timestamp() NOT NULL,
    deleted boolean DEFAULT false NOT NULL,
    conflicts jsonb DEFAULT '[]'::jsonb NOT NULL CHECK (jsonb_typeof(conflicts)='array'),
    CONSTRAINT report_batch_check CHECK ((end_offset > start_offset))
);

COMMENT ON COLUMN report_batch.conflicts IS '同一来源与字节区间按收到的 SHA-256 去重，保留第一次冲突的观测时间。';

CREATE TABLE report_inference_piece (
    id bigint NOT NULL,
    request_id text NOT NULL,
    attempt_id text NOT NULL,
    event_name text NOT NULL,
    event_index bigint NOT NULL,
    piece bigint NOT NULL,
    occurred_at timestamp with time zone NOT NULL,
    body bytea DEFAULT '\x'::bytea NOT NULL,
    output bytea DEFAULT '\x'::bytea NOT NULL,
    elastic_id text DEFAULT ''::text NOT NULL,
    stored_bytes integer NOT NULL,
    complete boolean NOT NULL,
    create_time timestamp with time zone DEFAULT statement_timestamp() NOT NULL,
    last_update_time timestamp with time zone DEFAULT statement_timestamp() NOT NULL,
    deleted boolean DEFAULT false NOT NULL,
    CONSTRAINT report_inference_piece_check CHECK ((((elastic_id = ''::text) AND (stored_bytes = (octet_length(body) + octet_length(output)))) OR ((elastic_id <> ''::text) AND (octet_length(body) = 0) AND (octet_length(output) = 0)))),
    frames jsonb DEFAULT '[]'::jsonb NOT NULL,
    CONSTRAINT report_inference_sse_block CHECK (frames = '[]'::jsonb OR
        (event_name = 'sse_chunk' AND elastic_id = '' AND jsonb_array_length(frames) >= 2 AND stored_bytes <= 32768)),
    CONSTRAINT report_inference_piece_stored_bytes_check CHECK ((stored_bytes >= 0))
) PARTITION BY RANGE (occurred_at);

COMMENT ON COLUMN report_inference_piece.body IS '空 elastic_id 表示本地字节，非空 ID 指向 ES。没有文本增量时 output 为零字节。';

COMMENT ON COLUMN report_inference_piece.output IS '空 elastic_id 表示本地字节，非空 ID 指向 ES。没有文本增量时 output 为零字节。';

COMMENT ON COLUMN report_inference_piece.elastic_id IS '空 elastic_id 表示本地字节，非空 ID 指向 ES。没有文本增量时 output 为零字节。';

COMMENT ON COLUMN report_inference_piece.frames IS '同批次、同请求、同尝试、同一 UTC 整分钟的 SSE 分片，按事件号及片号排列。每片保留原游标、时间和正文偏移；空数组表示单片。块的 event_index 是最大事件号。';

CREATE VIEW report_inference_frame AS
    SELECT id, request_id, attempt_id, event_name, event_index, piece, occurred_at,
           body, output, elastic_id, stored_bytes, complete, deleted, occurred_at AS storage_at
      FROM report_inference_piece WHERE frames = '[]'::jsonb
    UNION ALL
    SELECT f.id, p.request_id, p.attempt_id, p.event_name, f.event_index, f.piece, f.at,
           substring(p.body FROM f.body_at + 1 FOR f.body_len),
           substring(p.output FROM f.output_at + 1 FOR f.output_len),
           p.elastic_id, f.body_len + f.output_len, f.complete, p.deleted, p.occurred_at
      FROM report_inference_piece p
      CROSS JOIN LATERAL jsonb_to_recordset(p.frames) AS f(id bigint, event_index bigint, piece bigint,
            at timestamptz, complete boolean, body_at integer, body_len integer, output_at integer, output_len integer)
     WHERE p.frames <> '[]'::jsonb;

ALTER TABLE report_inference_piece ALTER COLUMN id ADD GENERATED ALWAYS AS IDENTITY (
    SEQUENCE NAME report_inference_piece_id_seq
    START WITH 1
    INCREMENT BY 1
    NO MINVALUE
    NO MAXVALUE
    CACHE 1
);

CREATE TABLE report_model_request (
    request_id text NOT NULL,
    request_bucket bigint NOT NULL,
    attempt_id text NOT NULL,
    occurred_at timestamp with time zone NOT NULL,
    api text NOT NULL,
    team_id text DEFAULT ''::text NOT NULL,
    user_id text DEFAULT ''::text NOT NULL,
    key_id text DEFAULT ''::text NOT NULL,
    public_model text DEFAULT ''::text NOT NULL,
    http_status integer DEFAULT '-1'::integer NOT NULL,
    duration_ms bigint DEFAULT '-1'::integer NOT NULL,
    create_time timestamp with time zone DEFAULT statement_timestamp() NOT NULL,
    last_update_time timestamp with time zone DEFAULT statement_timestamp() NOT NULL,
    deleted boolean DEFAULT false NOT NULL,
    finished boolean DEFAULT true NOT NULL,
    route_stats jsonb DEFAULT '{}'::jsonb NOT NULL,
    attempt_stats jsonb DEFAULT '{}'::jsonb NOT NULL,
    usage_attempts jsonb DEFAULT '{}'::jsonb NOT NULL,
    usage_expected integer DEFAULT -1 NOT NULL,
    usage_delivered_attempt text DEFAULT '' NOT NULL,
    usage_tokens bigint DEFAULT -1 NOT NULL,
    CONSTRAINT report_model_request_duration_ms_check CHECK ((duration_ms >= '-1'::integer)),
    CONSTRAINT report_model_request_http_status_check CHECK (((http_status = '-1'::integer) OR ((http_status >= 100) AND (http_status <= 599))))
) PARTITION BY RANGE (request_bucket);

-- Ordinary requests start and finish on the same UTC date. One shared entry covers all requests
-- crossing a given pair of dates, so completion-time searches can prune start-day partitions.
CREATE TABLE report_request_day_link (
    finished_day date NOT NULL,
    request_day date NOT NULL,
    create_time timestamptz DEFAULT statement_timestamp() NOT NULL,
    last_update_time timestamptz DEFAULT statement_timestamp() NOT NULL,
    deleted boolean DEFAULT false NOT NULL,
    PRIMARY KEY (finished_day, request_day),
    CHECK (finished_day <> request_day)
);

COMMENT ON COLUMN report_model_request.team_id IS '拒绝请求可在识别团队、用户、Key 或模型前结束，查询须按真实归属隔离。';

COMMENT ON COLUMN report_model_request.user_id IS '拒绝请求可在识别团队、用户、Key 或模型前结束，查询须按真实归属隔离。';

COMMENT ON COLUMN report_model_request.key_id IS '拒绝请求可在识别团队、用户、Key 或模型前结束，查询须按真实归属隔离。';

COMMENT ON COLUMN report_model_request.public_model IS '拒绝请求可在识别团队、用户、Key 或模型前结束，查询须按真实归属隔离。';

COMMENT ON COLUMN report_model_request.http_status IS '-1 表示未取得对应的 HTTP 状态或耗时，统计只读取已知样本。';

COMMENT ON COLUMN report_model_request.duration_ms IS '-1 表示未取得对应的 HTTP 状态或耗时，统计只读取已知样本。';

-- Broker outages use the request's UTC day. A claim owns one head per key while the broker ACK is outstanding.
CREATE TABLE billing_mq_outbox (
    outbox_day date NOT NULL DEFAULT DATE '1970-01-01', seq bigint GENERATED BY DEFAULT AS IDENTITY,
    event_id text NOT NULL DEFAULT '', request_id text NOT NULL DEFAULT '', attempt_id text NOT NULL DEFAULT '',
    service text NOT NULL DEFAULT '', event_type text NOT NULL DEFAULT '', partition_key text NOT NULL DEFAULT '',
    payload bytea NOT NULL DEFAULT ''::bytea, digest text NOT NULL DEFAULT '', sent boolean NOT NULL DEFAULT false,
    claim_id text NOT NULL DEFAULT '', claim_until timestamptz NOT NULL DEFAULT 'epoch',
    create_time timestamptz NOT NULL DEFAULT statement_timestamp(), last_update_time timestamptz NOT NULL DEFAULT statement_timestamp(),
    deleted boolean NOT NULL DEFAULT false, PRIMARY KEY(outbox_day,seq), UNIQUE(outbox_day,event_id)
) PARTITION BY RANGE(outbox_day);
CREATE INDEX billing_mq_outbox_pending ON billing_mq_outbox(seq) WHERE NOT sent AND NOT deleted;
CREATE INDEX billing_mq_outbox_key ON billing_mq_outbox(partition_key,seq) WHERE NOT sent AND NOT deleted;

-- Slot allocation is lazy per deployment and role. All clocks below are PostgreSQL clocks.
CREATE TABLE runtime_node_slot_pool (
    scope text NOT NULL, role text NOT NULL CHECK (role IN ('gateway','protocol')),
    slot_count integer DEFAULT 128 NOT NULL CHECK (slot_count BETWEEN 1 AND 1024),
    next_slot integer DEFAULT 0 NOT NULL CHECK (next_slot >= 0 AND next_slot < slot_count),
    create_time timestamptz DEFAULT statement_timestamp() NOT NULL, last_update_time timestamptz DEFAULT statement_timestamp() NOT NULL,
    deleted boolean DEFAULT false NOT NULL, PRIMARY KEY (scope,role)
);
CREATE TABLE runtime_node_slot (
    scope text NOT NULL, role text NOT NULL, slot_id integer NOT NULL CHECK (slot_id BETWEEN 0 AND 1023),
    state text DEFAULT 'clean' NOT NULL CHECK (state IN ('clean','active','recovering','cleanup_pending')),
    writer_epoch bigint DEFAULT 0 NOT NULL, holder_boot_id text DEFAULT '' NOT NULL, holder_pod_uid text DEFAULT '' NOT NULL,
    lease_until timestamptz DEFAULT 'epoch' NOT NULL, expired_at timestamptz DEFAULT 'epoch' NOT NULL,
    recovery_epoch bigint DEFAULT 0 NOT NULL, recovery_boot_id text DEFAULT '' NOT NULL, recovery_until timestamptz DEFAULT 'epoch' NOT NULL,
    manifest jsonb DEFAULT '[]' NOT NULL, manifest_ready boolean DEFAULT false NOT NULL, writer_bound boolean DEFAULT false NOT NULL,
    create_time timestamptz DEFAULT statement_timestamp() NOT NULL, last_update_time timestamptz DEFAULT statement_timestamp() NOT NULL,
    deleted boolean DEFAULT false NOT NULL, PRIMARY KEY (scope,role,slot_id)
);
CREATE UNIQUE INDEX runtime_node_slot_active_boot ON runtime_node_slot(scope,role,holder_boot_id) WHERE state='active' AND NOT deleted;
-- A returned slot can already have a new writer. Late audit leases and snapshots belong to its OLD epoch.
CREATE TABLE runtime_node_slot_archive (
    scope text NOT NULL, role text NOT NULL, slot_id integer NOT NULL, writer_epoch bigint NOT NULL,
    holder_boot_id text NOT NULL, holder_pod_uid text NOT NULL, manifest jsonb NOT NULL, expired_at timestamptz NOT NULL,
    retired boolean DEFAULT false NOT NULL, purge_due boolean DEFAULT false NOT NULL,
    audit_epoch bigint DEFAULT 0 NOT NULL, audit_boot_id text DEFAULT '' NOT NULL, audit_after timestamptz NOT NULL,
    create_time timestamptz DEFAULT statement_timestamp() NOT NULL, last_update_time timestamptz DEFAULT statement_timestamp() NOT NULL,
    deleted boolean DEFAULT false NOT NULL,
    -- Distinct file name and digest pairs refer to immutable, content-addressed snapshots on NFS.
    fragments jsonb DEFAULT '[]'::jsonb NOT NULL CHECK (jsonb_typeof(fragments)='array'),
    PRIMARY KEY (scope,role,slot_id,writer_epoch)
);
CREATE INDEX runtime_node_slot_due_audit ON runtime_node_slot_archive(scope,role,audit_after) WHERE NOT deleted;
CREATE TABLE report_source (
    id bigint NOT NULL,
    role text NOT NULL,
    instance text NOT NULL,
    stream text NOT NULL,
    segment character(64) NOT NULL,
    observed_offset bigint DEFAULT 0 NOT NULL,
    pending_since timestamp with time zone DEFAULT '1970-01-01 00:00:00+00'::timestamp with time zone NOT NULL,
    confirmed_offset bigint DEFAULT 0 NOT NULL,
    external_end bigint DEFAULT 0 NOT NULL,
    external_sha256 bytea DEFAULT '\x'::bytea NOT NULL,
    pending_line bytea DEFAULT '\x'::bytea NOT NULL,
    create_time timestamp with time zone DEFAULT statement_timestamp() NOT NULL,
    last_update_time timestamp with time zone DEFAULT statement_timestamp() NOT NULL,
    deleted boolean DEFAULT false NOT NULL,
    CONSTRAINT report_source_external_range CHECK ((external_end=0 AND octet_length(external_sha256)=0)
        OR (external_end>confirmed_offset AND octet_length(external_sha256)=32)),
    CONSTRAINT report_source_confirmed_offset_check CHECK ((confirmed_offset >= 0)),
    CONSTRAINT report_source_observed_offset_check CHECK ((observed_offset >= 0))
);

COMMENT ON COLUMN report_source.pending_since IS '全部确认后无积压起点，仅在有未确认数据时计算积压时长。';

ALTER TABLE report_source ALTER COLUMN id ADD GENERATED ALWAYS AS IDENTITY (
    SEQUENCE NAME report_source_id_seq
    START WITH 1
    INCREMENT BY 1
    NO MINVALUE
    NO MAXVALUE
    CACHE 1
);

CREATE TABLE report_trace_event (
    event_day date NOT NULL,
    identity_hash bytea NOT NULL,
    occurred_at timestamp with time zone NOT NULL,
    service text NOT NULL,
    event_name text NOT NULL,
    request_id text DEFAULT ''::text NOT NULL,
    attempt_id text DEFAULT ''::text NOT NULL,
    team_id text DEFAULT ''::text NOT NULL,
    public_model text DEFAULT ''::text NOT NULL,
    endpoint_id text DEFAULT ''::text NOT NULL,
    http_status integer DEFAULT '-1'::integer NOT NULL,
    duration_ms bigint DEFAULT '-1'::integer NOT NULL,
    payload text NOT NULL,
    create_time timestamp with time zone DEFAULT statement_timestamp() NOT NULL,
    last_update_time timestamp with time zone DEFAULT statement_timestamp() NOT NULL,
    deleted boolean DEFAULT false NOT NULL,
    CONSTRAINT report_trace_event_duration_ms_check CHECK ((duration_ms >= '-1'::integer)),
    CONSTRAINT report_trace_event_http_status_check CHECK (((http_status = '-1'::integer) OR ((http_status >= 100) AND (http_status <= 599))))
)
PARTITION BY RANGE (event_day);

COMMENT ON COLUMN report_trace_event.request_id IS '进程、请求、尝试级别的链路事件携带不同的关联键，聚合只计实际出现的身份。';

COMMENT ON COLUMN report_trace_event.attempt_id IS '进程、请求、尝试级别的链路事件携带不同的关联键，聚合只计实际出现的身份。';

COMMENT ON COLUMN report_trace_event.team_id IS '进程、请求、尝试级别的链路事件携带不同的关联键，聚合只计实际出现的身份。';

COMMENT ON COLUMN report_trace_event.public_model IS '进程、请求、尝试级别的链路事件携带不同的关联键，聚合只计实际出现的身份。';

COMMENT ON COLUMN report_trace_event.endpoint_id IS '进程、请求、尝试级别的链路事件携带不同的关联键，聚合只计实际出现的身份。';

COMMENT ON COLUMN report_trace_event.http_status IS '-1 表示该事件没有对应的 HTTP 状态或耗时。';

COMMENT ON COLUMN report_trace_event.duration_ms IS '-1 表示该事件没有对应的 HTTP 状态或耗时。';

CREATE TABLE routing_channel_health (
    scope text NOT NULL,
    epoch bigint DEFAULT 0 NOT NULL,
    cooldown_until timestamp with time zone DEFAULT '1970-01-01 00:00:00+00'::timestamp with time zone NOT NULL,
    reason text DEFAULT ''::text NOT NULL,
    strikes integer DEFAULT 0 NOT NULL,
    server_samples jsonb DEFAULT '{}'::jsonb NOT NULL,
    probe_token uuid DEFAULT '00000000-0000-0000-0000-000000000000'::uuid NOT NULL,
    lease_until timestamp with time zone DEFAULT '1970-01-01 00:00:00+00'::timestamp with time zone NOT NULL,
    create_time timestamp with time zone DEFAULT statement_timestamp() NOT NULL,
    last_update_time timestamp with time zone DEFAULT statement_timestamp() NOT NULL,
    deleted boolean DEFAULT false NOT NULL,
    CONSTRAINT routing_channel_health_check CHECK (((lease_until = '1970-01-01 00:00:00+00'::timestamp with time zone) = (probe_token = '00000000-0000-0000-0000-000000000000'::uuid)))
);

COMMENT ON COLUMN routing_channel_health.cooldown_until IS 'UTC epoch 表示未冷却或未签发租约。未签发时 token 为全零 UUID，过期持有人不可确认探测。';

COMMENT ON COLUMN routing_channel_health.probe_token IS 'UTC epoch 表示未冷却或未签发租约。未签发时 token 为全零 UUID，过期持有人不可确认探测。';

COMMENT ON COLUMN routing_channel_health.lease_until IS 'UTC epoch 表示未冷却或未签发租约。未签发时 token 为全零 UUID，过期持有人不可确认探测。';

CREATE TABLE runtime_node_sample (
    boot_id uuid NOT NULL,
    sampled_at timestamp with time zone NOT NULL,
    module text NOT NULL,
    data jsonb NOT NULL,
    create_time timestamp with time zone DEFAULT statement_timestamp() NOT NULL,
    last_update_time timestamp with time zone DEFAULT statement_timestamp() NOT NULL,
    deleted boolean DEFAULT false NOT NULL
) PARTITION BY RANGE (sampled_at);

CREATE TABLE async_task_attempt (
    request_id uuid NOT NULL,
    attempt_id uuid NOT NULL,
    retry_number integer NOT NULL,
    started_at timestamp with time zone DEFAULT now() NOT NULL,
    outcome text DEFAULT 'awaiting_response'::text NOT NULL,
    observed_at timestamp with time zone DEFAULT '1970-01-01 00:00:00+00'::timestamp with time zone NOT NULL,
    provider_status integer DEFAULT '-1'::integer NOT NULL,
    provider_message text DEFAULT ''::text NOT NULL,
    provider_task_id text DEFAULT ''::text NOT NULL,
    create_time timestamp with time zone DEFAULT statement_timestamp() NOT NULL,
    last_update_time timestamp with time zone DEFAULT statement_timestamp() NOT NULL,
    deleted boolean DEFAULT false NOT NULL,
    CONSTRAINT async_task_attempt_outcome_check CHECK ((outcome = ANY (ARRAY['awaiting_response'::text, 'accepted'::text, 'acceptance_unknown'::text, 'retry_pending'::text, 'rejected'::text]))),
    CONSTRAINT async_task_attempt_provider_status_check CHECK (((provider_status = '-1'::integer) OR ((provider_status >= 100) AND (provider_status <= 599))))
);

COMMENT ON COLUMN async_task_attempt.outcome IS '发送后等回包为 awaiting_response，observed_at 为 UTC epoch。收到有效任务号才能绑定，缺省任务号为空串。';

COMMENT ON COLUMN async_task_attempt.observed_at IS '发送后等回包为 awaiting_response，observed_at 为 UTC epoch。收到有效任务号才能绑定，缺省任务号为空串。';

COMMENT ON COLUMN async_task_attempt.provider_status IS '-1 表示未收到供应商 HTTP 状态。';

COMMENT ON COLUMN async_task_attempt.provider_task_id IS '发送后等回包为 awaiting_response，observed_at 为 UTC epoch。收到有效任务号才能绑定，缺省任务号为空串。';

CREATE TABLE portal_notice (
    id uuid PRIMARY KEY,
    kind varchar(24) NOT NULL CHECK (kind IN ('announcement','release')),
    published boolean DEFAULT false NOT NULL,
    -- Keep the original date ordering and date precision for paged releases. Announcements never sort by this date.
    release_date date DEFAULT DATE '1970-01-01' NOT NULL,
    payload jsonb DEFAULT '{}'::jsonb NOT NULL CHECK (jsonb_typeof(payload)='object'),
    create_time timestamptz DEFAULT statement_timestamp() NOT NULL,
    last_update_time timestamptz DEFAULT statement_timestamp() NOT NULL,
    deleted boolean DEFAULT false NOT NULL,
    CONSTRAINT portal_notice_fields CHECK ((jsonb_typeof(payload->'title')='string' AND CASE kind
        WHEN 'announcement' THEN payload->>'level' IN ('info','warn','danger')
            AND payload->>'scope' IN ('all','authenticated') AND jsonb_typeof(payload->'content')='string'
        WHEN 'release' THEN payload->>'category' IN ('model','feature','protocol','pricing','deprecation')
            AND jsonb_typeof(payload->'version')='string' AND jsonb_typeof(payload->'summary')='string'
            AND jsonb_typeof(payload->'models')='array' AND jsonb_typeof(payload->'highlights')='array'
    END) IS TRUE)
);

-- Primary keys, uniqueness and indexes

CREATE INDEX catalog_endpoint_concurrency_pool ON catalog_endpoint (provider_concurrency_key,id)
    WHERE provider_concurrency_key<>'';

ALTER TABLE ONLY account_affinity
    ADD CONSTRAINT account_affinity_pkey PRIMARY KEY (key_id, model, api, business_id);

ALTER TABLE ONLY account_api_key
    ADD CONSTRAINT account_api_key_digest_key UNIQUE (digest);

ALTER TABLE ONLY account_api_key
    ADD CONSTRAINT account_api_key_pkey PRIMARY KEY (id);

ALTER TABLE customer_rate_token_window
    ADD CONSTRAINT customer_rate_token_window_pkey PRIMARY KEY (request_id,admission_day);

ALTER TABLE ONLY account_member
    ADD CONSTRAINT account_member_pkey PRIMARY KEY (user_id, team_id);

ALTER TABLE ONLY account_session
    ADD CONSTRAINT account_session_pkey PRIMARY KEY (digest);

CREATE UNIQUE INDEX account_team_sibling_name ON account_team(parent_team_id,name) WHERE NOT deleted;
CREATE UNIQUE INDEX account_team_external_department ON account_team(external_source_id,external_dept_id)
    WHERE NOT deleted AND external_source_id <> '' AND external_dept_id <> '';
CREATE INDEX account_team_org_prefix ON account_team(org_path COLLATE "C") WHERE NOT deleted;

ALTER TABLE ONLY account_team
    ADD CONSTRAINT account_team_pkey PRIMARY KEY (id);

COMMENT ON COLUMN account_team.expires_at IS '试用或签约截止时刻，infinity 表示长期有效。到期仅停止新模型调用。';

CREATE TABLE account_team_version (
    version_id uuid PRIMARY KEY,
    team_id uuid NOT NULL REFERENCES account_team(id),
    effective_at timestamptz NOT NULL,
    org_path text DEFAULT '/' NOT NULL,
    snapshot jsonb DEFAULT '{}'::jsonb NOT NULL CHECK (jsonb_typeof(snapshot)='object'),
    create_time timestamptz DEFAULT statement_timestamp() NOT NULL,
    last_update_time timestamptz DEFAULT statement_timestamp() NOT NULL,
    deleted boolean DEFAULT false NOT NULL
);
CREATE INDEX account_team_version_at ON account_team_version(team_id,effective_at DESC,version_id DESC) WHERE NOT deleted;
CREATE INDEX account_team_version_path ON account_team_version(org_path COLLATE "C",effective_at DESC) WHERE NOT deleted;
COMMENT ON TABLE account_team_version IS '团队及组织树变更的时点快照。历史成本按受理时间取当时的版本，缺失时只保留原团队 ID。';
COMMENT ON COLUMN account_team_version.deleted IS '标记版本自身失效。团队即使已经停用或删除，旧版本仍可用于历史对账。';

ALTER TABLE ONLY account_user
    ADD CONSTRAINT account_user_login_key UNIQUE (login);

ALTER TABLE ONLY account_user
    ADD CONSTRAINT account_user_pkey PRIMARY KEY (id);

ALTER TABLE ONLY alert_channel
    ADD CONSTRAINT alert_channel_pkey PRIMARY KEY (id);

ALTER TABLE ONLY alert_delivery
    ADD CONSTRAINT alert_delivery_event_key_channel_id_key UNIQUE (event_key, channel_id);

ALTER TABLE ONLY alert_delivery
    ADD CONSTRAINT alert_delivery_pkey PRIMARY KEY (id);

ALTER TABLE ONLY alert_rule
    ADD CONSTRAINT alert_rule_pkey PRIMARY KEY (id);

ALTER TABLE ONLY batch_meter_item
    ADD CONSTRAINT batch_meter_item_pkey PRIMARY KEY (batch_id, request_id);

ALTER TABLE ONLY async_task_resource
    ADD CONSTRAINT async_task_resource_pkey PRIMARY KEY (id);

ALTER TABLE ONLY billing_adjustment
    ADD CONSTRAINT billing_adjustment_pkey PRIMARY KEY (id);

ALTER TABLE billing_attempt
    ADD CONSTRAINT billing_attempt_pkey PRIMARY KEY (request_id, attempt_id, ledger_week);

ALTER TABLE ONLY billing_credit_receipt
    ADD CONSTRAINT billing_credit_receipt_pkey PRIMARY KEY (team_id, reference);

ALTER TABLE billing_evidence
    ADD CONSTRAINT billing_evidence_pkey PRIMARY KEY (request_id, evidence_day, event, attempt_key, fingerprint);

ALTER TABLE ONLY billing_native_owner
    ADD CONSTRAINT billing_native_owner_pkey PRIMARY KEY (request_id);

ALTER TABLE ONLY billing_native_usage
    ADD CONSTRAINT billing_native_usage_billing_id_key UNIQUE (billing_id);

ALTER TABLE ONLY billing_native_usage
    ADD CONSTRAINT billing_native_usage_pkey PRIMARY KEY (endpoint_id, event_kind, item_id);

ALTER TABLE billing_request
    ADD CONSTRAINT billing_request_pkey PRIMARY KEY (request_id, ledger_week);

ALTER TABLE ONLY billing_supplier_statement
    ADD CONSTRAINT billing_supplier_statement_pkey PRIMARY KEY (endpoint_id, reference);

ALTER TABLE billing_wallet_entry
    ADD CONSTRAINT billing_wallet_entry_pkey PRIMARY KEY (kind, reference, ledger_week);

ALTER TABLE ONLY billing_wallet
    ADD CONSTRAINT billing_wallet_pkey PRIMARY KEY (team_id);

ALTER TABLE ONLY routing_business_pool
    ADD CONSTRAINT routing_business_pool_pkey PRIMARY KEY (id);

ALTER TABLE ONLY catalog_endpoint
    ADD CONSTRAINT catalog_endpoint_id_model_id_key UNIQUE (id, model_id);

ALTER TABLE ONLY catalog_endpoint
    ADD CONSTRAINT catalog_endpoint_pkey PRIMARY KEY (id);

ALTER TABLE ONLY catalog_model
    ADD CONSTRAINT catalog_model_pkey PRIMARY KEY (id);

ALTER TABLE ONLY catalog_model
    ADD CONSTRAINT catalog_model_vendor_id_model_code_key UNIQUE (vendor_id, model_code);

ALTER TABLE ONLY catalog_prepaid_batch_grant
    ADD CONSTRAINT catalog_prepaid_batch_grant_pkey PRIMARY KEY (team_id, public_model, endpoint_id);

ALTER TABLE ONLY catalog_provider
    ADD CONSTRAINT catalog_provider_pkey PRIMARY KEY (id);

ALTER TABLE ONLY catalog_publication_endpoint
    ADD CONSTRAINT catalog_publication_endpoint_pkey PRIMARY KEY (public_model, endpoint_id);

ALTER TABLE ONLY catalog_publication
    ADD CONSTRAINT catalog_publication_pkey PRIMARY KEY (public_model);

ALTER TABLE ONLY catalog_global_policy
    ADD CONSTRAINT catalog_global_policy_pkey PRIMARY KEY (id);

ALTER TABLE ONLY catalog_vendor
    ADD CONSTRAINT catalog_vendor_pkey PRIMARY KEY (id);

ALTER TABLE customer_concurrency_lease
    ADD CONSTRAINT customer_concurrency_lease_operation_id_rule_id_key UNIQUE (operation_id, rule_id, operation_expires_at_ms);

ALTER TABLE customer_concurrency_lease
    ADD CONSTRAINT customer_concurrency_lease_pkey PRIMARY KEY (lease_id, operation_expires_at_ms);

ALTER TABLE ONLY customer_concurrency_limit
    ADD CONSTRAINT customer_concurrency_limit_pkey PRIMARY KEY (rule_id);

ALTER TABLE ONLY customer_concurrency_limit
    ADD CONSTRAINT customer_concurrency_limit_team_id_scope_target_key UNIQUE (team_id, scope, target);

ALTER TABLE ONLY inbox_campaign
    ADD CONSTRAINT inbox_campaign_pkey PRIMARY KEY (id);

ALTER TABLE ONLY inbox_recipient
    ADD CONSTRAINT inbox_recipient_pkey PRIMARY KEY (campaign_id, user_id);

ALTER TABLE ONLY batch_file
    ADD CONSTRAINT batch_file_pkey PRIMARY KEY (endpoint_id, file_id);

ALTER TABLE ONLY batch_file_row
    ADD CONSTRAINT batch_file_row_pkey PRIMARY KEY (endpoint_id, file_id, custom_hash);

ALTER TABLE ONLY media_batch_item
    ADD CONSTRAINT media_batch_item_attempt_id_key UNIQUE (attempt_id);

ALTER TABLE ONLY media_batch_item
    ADD CONSTRAINT media_batch_item_batch_id_custom_id_key UNIQUE (batch_id, custom_id);

ALTER TABLE ONLY media_batch_item
    ADD CONSTRAINT media_batch_item_batch_id_position_key UNIQUE (batch_id, "position");

ALTER TABLE ONLY media_batch_item
    ADD CONSTRAINT media_batch_item_pkey PRIMARY KEY (request_id);

ALTER TABLE ONLY media_batch
    ADD CONSTRAINT media_batch_pkey PRIMARY KEY (id);

ALTER TABLE ONLY media_batch
    ADD CONSTRAINT media_batch_team_id_idempotency_key_key UNIQUE (team_id, idempotency_key);

ALTER TABLE ONLY operator_account
    ADD CONSTRAINT operator_account_login_key UNIQUE (login);

ALTER TABLE ONLY operator_account
    ADD CONSTRAINT operator_account_pkey PRIMARY KEY (user_id);

ALTER TABLE operator_audit
    ADD CONSTRAINT operator_audit_pkey PRIMARY KEY (id,create_time);

ALTER TABLE ONLY operator_system_state
    ADD CONSTRAINT operator_system_state_pkey PRIMARY KEY (singleton);

ALTER TABLE ONLY operator_session
    ADD CONSTRAINT operator_session_pkey PRIMARY KEY (digest);

ALTER TABLE ONLY pricing_card
    ADD CONSTRAINT pricing_card_pkey PRIMARY KEY (id);

ALTER TABLE ONLY pricing_card_version
    ADD CONSTRAINT pricing_card_version_card_id_effective_at_key UNIQUE (card_id, effective_at);

ALTER TABLE ONLY pricing_card_version
    ADD CONSTRAINT pricing_card_version_pkey PRIMARY KEY (version_id);

ALTER TABLE ONLY pricing_endpoint_version
    ADD CONSTRAINT pricing_endpoint_version_endpoint_id_purpose_effective_at_key UNIQUE (endpoint_id, purpose, effective_at);

ALTER TABLE ONLY pricing_endpoint_version
    ADD CONSTRAINT pricing_endpoint_version_pkey PRIMARY KEY (version_id);

ALTER TABLE ONLY pricing_group
    ADD CONSTRAINT pricing_group_pkey PRIMARY KEY (id);

ALTER TABLE ONLY pricing_group_version
    ADD CONSTRAINT pricing_group_version_group_id_effective_at_key UNIQUE (group_id, effective_at);

ALTER TABLE ONLY pricing_group_version
    ADD CONSTRAINT pricing_group_version_pkey PRIMARY KEY (version_id);

ALTER TABLE ONLY pricing_policy_version
    ADD CONSTRAINT pricing_policy_version_pkey PRIMARY KEY (version_id);

ALTER TABLE ONLY pricing_policy_version
    ADD CONSTRAINT pricing_policy_version_public_model_effective_at_key UNIQUE (public_model, effective_at);

ALTER TABLE ONLY pricing_team_terms
    ADD CONSTRAINT pricing_team_terms_pkey PRIMARY KEY (version_id);

ALTER TABLE ONLY pricing_team_terms
    ADD CONSTRAINT pricing_team_terms_team_id_effective_at_key UNIQUE (team_id, effective_at);

ALTER TABLE provider_concurrency_grant
    ADD CONSTRAINT provider_concurrency_grant_pkey PRIMARY KEY (request_id, allocation_round);

ALTER TABLE ONLY provider_concurrency
    ADD CONSTRAINT provider_concurrency_pkey PRIMARY KEY (provider_concurrency_key);

ALTER TABLE provider_concurrency_pod
    ADD CONSTRAINT provider_concurrency_pod_pkey PRIMARY KEY (pod_id,heartbeat_day);

ALTER TABLE ONLY redemption_code
    ADD CONSTRAINT redemption_code_code_key UNIQUE (code);

ALTER TABLE ONLY redemption_code
    ADD CONSTRAINT redemption_code_pkey PRIMARY KEY (id);

ALTER TABLE report_archive
    ADD CONSTRAINT report_archive_cursor_id_key UNIQUE (cursor_id, create_time);

ALTER TABLE report_archive_piece
    ADD CONSTRAINT report_archive_piece_pkey PRIMARY KEY (archive_id, archived_at, piece);

ALTER TABLE report_archive
    ADD CONSTRAINT report_archive_pkey PRIMARY KEY (id, create_time);

ALTER TABLE ONLY report_batch
    ADD CONSTRAINT report_batch_pkey PRIMARY KEY (source_id, start_offset, end_offset);

ALTER TABLE report_inference_piece
    ADD CONSTRAINT report_inference_piece_pkey PRIMARY KEY (id, occurred_at);

ALTER TABLE report_inference_piece
    ADD CONSTRAINT report_inference_piece_event_key UNIQUE (request_id, attempt_id, event_name, event_index, piece, occurred_at);

ALTER TABLE report_model_request
    ADD CONSTRAINT report_model_request_pkey PRIMARY KEY (request_id, request_bucket);

ALTER TABLE ONLY report_source
    ADD CONSTRAINT report_source_pkey PRIMARY KEY (id);

ALTER TABLE ONLY report_source
    ADD CONSTRAINT report_source_role_instance_stream_segment_key UNIQUE (role, instance, stream, segment);

ALTER TABLE report_trace_event
    ADD CONSTRAINT report_trace_event_pkey PRIMARY KEY (event_day, identity_hash);

ALTER TABLE ONLY routing_channel_health
    ADD CONSTRAINT routing_channel_health_pkey PRIMARY KEY (scope);

ALTER TABLE runtime_node_sample
    ADD CONSTRAINT runtime_node_sample_pkey PRIMARY KEY (boot_id, module, sampled_at);

ALTER TABLE ONLY async_task_attempt
    ADD CONSTRAINT async_task_attempt_pkey PRIMARY KEY (request_id, attempt_id);

ALTER TABLE ONLY async_task_attempt
    ADD CONSTRAINT async_task_attempt_request_id_retry_number_key UNIQUE (request_id, retry_number);

CREATE UNIQUE INDEX async_task_resource_submission_request ON async_task_resource (submission_request_id)
    WHERE submission_request_id <> '00000000-0000-0000-0000-000000000000'::uuid;

CREATE UNIQUE INDEX billing_request_native_bill ON billing_request (hold_native_billing_id,ledger_week)
    WHERE hold_native_billing_id <> '';

CREATE INDEX account_key_owner ON account_api_key USING btree (user_id, team_id);

CREATE INDEX account_key_team ON account_api_key USING btree (team_id) WHERE (NOT deleted);

CREATE INDEX account_session_expiry ON account_session USING btree (expires_at) WHERE (NOT deleted);

CREATE INDEX account_session_owner ON account_session (user_id) WHERE NOT deleted;

CREATE UNIQUE INDEX account_user_email ON account_user USING btree (email) WHERE ((email)::text <> ''::text);

CREATE UNIQUE INDEX account_user_phone ON account_user USING btree (phone) WHERE ((phone)::text <> ''::text);

CREATE INDEX alert_delivery_ready ON alert_delivery USING btree (next_attempt) WHERE ((NOT deleted) AND (status = ANY (ARRAY['pending'::text, 'sending'::text])));

CREATE INDEX async_task_resource_due ON async_task_resource USING btree (next_poll_at) WHERE ((NOT deleted) AND (kind = 'batch'::text) AND (upstream_id <> ''::text) AND (meter_status = 'pending'::text));
CREATE INDEX async_task_resource_timeout ON async_task_resource (poll_deadline) WHERE kind IN ('batch','media') AND NOT deleted
    AND poll_deadline>TIMESTAMPTZ 'epoch' AND timed_out_at=TIMESTAMPTZ 'epoch' AND meter_status<>'collected' AND task_status<>'rejected';
CREATE INDEX async_task_resource_timeout_history ON async_task_resource (timed_out_at DESC) WHERE timed_out_at>TIMESTAMPTZ 'epoch' AND NOT deleted;

CREATE INDEX async_task_resource_owner_page ON async_task_resource USING btree (team_id, kind, created_at_ms, id);

CREATE UNIQUE INDEX async_task_resource_provider_receipt ON async_task_resource USING btree (kind, endpoint_id, upstream_id) WHERE (upstream_id <> ''::text);

CREATE INDEX billing_adjustment_request ON billing_adjustment USING btree (request_id, attempt_id);

CREATE INDEX billing_endpoint_period ON billing_attempt USING btree (endpoint_id, started_at);

CREATE INDEX billing_native_usage_observed ON billing_native_usage USING btree (observed_at DESC);

CREATE INDEX billing_native_usage_request ON billing_native_usage USING btree (request_id);

CREATE INDEX billing_team_period ON billing_request USING btree (team_id, accepted_at, request_id);

CREATE INDEX billing_customer_rate_period ON billing_request (accepted_at,key_id)
    WHERE NOT deleted AND key_id <> '00000000-0000-0000-0000-000000000000';

CREATE TABLE customer_rate_dirty_bucket (
    bucket bigint PRIMARY KEY,
    revision bigint DEFAULT 1 NOT NULL,
    exported_revision bigint DEFAULT 0 NOT NULL,
    create_time timestamptz DEFAULT statement_timestamp() NOT NULL,
    last_update_time timestamptz DEFAULT statement_timestamp() NOT NULL,
    deleted boolean DEFAULT false NOT NULL
) PARTITION BY RANGE (bucket);

CREATE UNIQUE INDEX routing_business_pool_selector ON routing_business_pool USING btree (public_model, api, audience, business_id) WHERE (NOT deleted);

CREATE INDEX catalog_publication_endpoint_source ON catalog_publication_endpoint USING btree (endpoint_id, model_id);

CREATE INDEX credit_open_holds ON billing_request USING btree (hold_team_id, hold_currency) WHERE ((NOT hold_wallet_backed) AND (hold_state = ANY (ARRAY['held'::text, 'review'::text])) AND (NOT hold_deleted) AND (NOT deleted));

CREATE INDEX customer_concurrency_active_leases ON customer_concurrency_lease USING btree (rule_id, expires_at_ms) WHERE ((remaining > 0) AND (NOT deleted));

CREATE UNIQUE INDEX inbox_event_id ON inbox_campaign USING btree (event_key) WHERE (event_key <> ''::text);

CREATE INDEX inbox_person ON inbox_recipient USING btree (user_id, create_time DESC, campaign_id) WHERE (NOT deleted);

CREATE INDEX key_booked_sales ON billing_request USING btree (key_id, accepted_at) WHERE ((sale_amount >= (0)::numeric) AND (NOT deleted));

CREATE INDEX key_budget_open ON billing_request USING btree (hold_key_id, hold_accepted_at) WHERE ((hold_state = ANY (ARRAY['held'::text, 'review'::text])) AND (NOT hold_deleted) AND (NOT deleted));

CREATE INDEX media_batch_item_due ON media_batch_item (expires_at) WHERE state IN ('queued','claimed') AND NOT deleted;

CREATE INDEX media_batch_item_unconfirmed ON media_batch_item (expires_at) WHERE state='executing' AND NOT deleted;
CREATE INDEX media_batch_item_queue_deadline ON media_batch_item (queue_deadline) WHERE state IN ('queued','claimed') AND NOT deleted;
CREATE INDEX media_batch_item_review_history ON media_batch_item (reviewed_at DESC) WHERE reviewed_at>TIMESTAMPTZ 'epoch' AND NOT deleted;

CREATE INDEX media_batch_team_page ON media_batch USING btree (team_id, create_time DESC, id) WHERE (NOT deleted);

CREATE INDEX async_task_resource_media_due ON async_task_resource USING btree (next_poll_at, id) WHERE ((NOT deleted) AND (kind = 'media'::text) AND (upstream_id <> ''::text) AND (meter_status = 'pending'::text));

CREATE INDEX operator_audit_user ON operator_audit USING btree (user_id, id DESC) WHERE (NOT deleted);

CREATE INDEX operator_audit_period ON operator_audit (create_time, id) WHERE NOT deleted;

CREATE INDEX operator_audit_team ON operator_audit (team_id,action,id DESC)
    WHERE NOT deleted AND team_id <> '00000000-0000-0000-0000-000000000000';

CREATE INDEX operator_audit_action ON operator_audit (action,id DESC) WHERE NOT deleted AND action <> '';

CREATE INDEX operator_audit_target ON operator_audit (target_id,id DESC) WHERE NOT deleted AND target_id <> '';

CREATE UNIQUE INDEX account_playground_key ON account_api_key (user_id, team_id) WHERE playground AND NOT deleted;

CREATE UNIQUE INDEX operator_diagnostic_key ON account_api_key USING btree (user_id) WHERE (diagnostic AND (NOT deleted));

CREATE INDEX operator_session_expiry ON operator_session USING btree (expires_at) WHERE (NOT deleted);

CREATE INDEX operator_session_owner ON operator_session (user_id) WHERE NOT deleted;

CREATE INDEX provider_concurrency_active_pods ON provider_concurrency_pod USING btree (seen_round, pod_id) WHERE (NOT deleted);

CREATE INDEX provider_concurrency_grant_expiry ON provider_concurrency_grant USING btree (expires_at_ms);

CREATE INDEX provider_concurrency_grant_pod ON provider_concurrency_grant USING btree (pod_id, expires_at_ms);

CREATE INDEX provider_concurrency_open_grants ON provider_concurrency_grant USING btree (provider_concurrency_key, expires_at_ms) WHERE ((remaining > 0) AND (NOT deleted));

CREATE INDEX realtime_unarmed_expiry ON billing_request USING btree (hold_accepted_at) WHERE ((hold_realtime_session <> ''::text) AND (NOT hold_realtime_armed) AND (hold_state = 'held'::text) AND (NOT hold_deleted) AND (NOT deleted));

CREATE INDEX redemption_created ON redemption_code USING btree (create_time DESC, id) WHERE (NOT deleted);

CREATE INDEX report_archive_key ON report_archive USING btree (key_id, cursor_id) WHERE (NOT deleted);

CREATE INDEX report_archive_owner ON report_archive USING btree (team_id, user_id, cursor_id) WHERE (NOT deleted);

CREATE INDEX report_archive_request ON report_archive USING btree (request_id, cursor_id) WHERE (NOT deleted);

CREATE INDEX report_inference_request ON report_inference_piece USING btree (request_id, id) WHERE ((piece = 0) AND (NOT deleted));

CREATE INDEX report_model_request_key ON report_model_request USING btree (key_id, occurred_at DESC) WHERE ((key_id <> ''::text) AND (NOT deleted));

CREATE INDEX report_model_request_rate ON report_model_request (request_bucket, key_id) WHERE NOT deleted AND key_id<>'';

CREATE INDEX report_model_request_received ON report_model_request USING brin (create_time) WHERE NOT deleted AND key_id<>'';

CREATE INDEX report_model_request_owner ON report_model_request USING btree (team_id, user_id, occurred_at DESC, request_id DESC) WHERE (NOT deleted);

CREATE INDEX report_model_request_time ON report_model_request USING btree (occurred_at DESC, request_id DESC);

CREATE INDEX report_stalled_billing ON report_source USING btree (pending_since, role, instance) WHERE ((stream = 'billing'::text) AND (pending_since <> '1970-01-01 00:00:00+00'::timestamp with time zone) AND (NOT deleted));

CREATE INDEX report_trace_endpoint ON report_trace_event USING btree (endpoint_id, occurred_at);

CREATE INDEX report_trace_model ON report_trace_event USING btree (public_model, occurred_at);

CREATE INDEX report_trace_request ON report_trace_event USING btree (request_id, occurred_at);

CREATE INDEX report_trace_status ON report_trace_event USING btree (http_status, occurred_at);

CREATE INDEX report_trace_team ON report_trace_event USING btree (team_id, occurred_at);

CREATE INDEX report_trace_time ON report_trace_event USING btree (occurred_at);

CREATE INDEX routing_channel_probe ON routing_channel_health USING btree (probe_token) WHERE ((lease_until <> '1970-01-01 00:00:00+00'::timestamp with time zone) AND (NOT deleted));

CREATE TABLE routing_ttft_recent (
    endpoint_id text NOT NULL,
    api text NOT NULL,
    samples jsonb DEFAULT '[]'::jsonb NOT NULL,
    create_time timestamptz DEFAULT statement_timestamp() NOT NULL,
    last_update_time timestamptz DEFAULT statement_timestamp() NOT NULL,
    deleted boolean DEFAULT false NOT NULL,
    PRIMARY KEY (endpoint_id,api)
);

CREATE INDEX runtime_node_time ON runtime_node_sample USING btree (sampled_at);

CREATE INDEX async_task_resource_active_provider_concurrency ON async_task_resource USING btree (concurrency_provider_key) WHERE ((concurrency_provider_key <> ''::text) AND (concurrency_released_at = '1970-01-01 00:00:00+00'::timestamp with time zone));

CREATE INDEX async_task_resource_recent ON async_task_resource USING btree (created_at_ms DESC, id) WHERE (kind = ANY (ARRAY['batch'::text, 'media'::text]));

CREATE INDEX async_task_resource_status_recent ON async_task_resource USING btree (task_status, created_at_ms DESC, id) WHERE (kind = ANY (ARRAY['batch'::text, 'media'::text]));

CREATE INDEX async_task_resource_submission_due ON async_task_resource USING btree (next_recovery_at) WHERE ((NOT deleted) AND (upstream_id = ''::text) AND (next_recovery_at <> '1970-01-01 00:00:00+00'::timestamp with time zone));

CREATE INDEX portal_notice_release_date ON portal_notice (release_date DESC,create_time DESC,id) WHERE kind='release' AND NOT deleted;

CREATE UNIQUE INDEX wallet_batch_item ON billing_request USING btree (hold_batch_parent, hold_batch_custom_hash, ledger_week) WHERE (hold_batch_parent <> '00000000-0000-0000-0000-000000000000'::uuid);

CREATE INDEX wallet_entries_by_team ON billing_wallet_entry USING btree (team_id, create_time, kind, reference);

CREATE INDEX wallet_overdue_reservations ON billing_request USING btree (hold_created_at, hold_team_id) WHERE ((hold_state = ANY (ARRAY['held'::text, 'review'::text])) AND (hold_amount > (0)::numeric) AND (NOT hold_deleted) AND (NOT deleted));

CREATE INDEX wallet_reservations_by_team ON billing_request (hold_team_id,hold_state,hold_created_at)
    WHERE hold_state IN ('held','review') AND NOT hold_deleted AND NOT deleted;

-- Most settled holds share the bill's owner and UTC day. Early release and separately posted native charges can differ.
CREATE INDEX wallet_hold_history_exceptions ON billing_request (hold_team_id,hold_created_at)
    WHERE hold_wallet_backed AND hold_state IN ('settled','released') AND NOT hold_deleted AND NOT deleted
      AND (hold_team_id<>team_id OR (hold_created_at AT TIME ZONE 'UTC')::date<>(accepted_at AT TIME ZONE 'UTC')::date);

-- Foreign keys

ALTER TABLE ONLY account_affinity
    ADD CONSTRAINT account_affinity_key_id_fkey FOREIGN KEY (key_id) REFERENCES account_api_key(id) ON DELETE CASCADE;

ALTER TABLE ONLY account_api_key
    ADD CONSTRAINT account_api_key_user_id_team_id_fkey FOREIGN KEY (user_id, team_id) REFERENCES account_member(user_id, team_id) ON DELETE CASCADE;

ALTER TABLE ONLY account_member
    ADD CONSTRAINT account_member_team_id_fkey FOREIGN KEY (team_id) REFERENCES account_team(id) ON DELETE CASCADE;

ALTER TABLE ONLY account_member_source ADD FOREIGN KEY (user_id,team_id) REFERENCES account_member(user_id,team_id) ON DELETE CASCADE;
ALTER TABLE ONLY external_identity ADD FOREIGN KEY (user_id) REFERENCES account_user(id);

ALTER TABLE ONLY account_member
    ADD CONSTRAINT account_member_user_id_fkey FOREIGN KEY (user_id) REFERENCES account_user(id) ON DELETE CASCADE;

ALTER TABLE ONLY account_session
    ADD CONSTRAINT account_session_user_id_fkey FOREIGN KEY (user_id) REFERENCES account_user(id) ON DELETE CASCADE;

ALTER TABLE ONLY alert_delivery
    ADD CONSTRAINT alert_delivery_channel_id_fkey FOREIGN KEY (channel_id) REFERENCES alert_channel(id);

ALTER TABLE ONLY batch_meter_item
    ADD CONSTRAINT batch_meter_item_batch_id_fkey FOREIGN KEY (batch_id) REFERENCES async_task_resource(id);

ALTER TABLE ONLY async_task_resource
    ADD CONSTRAINT async_task_resource_team_id_fkey FOREIGN KEY (team_id) REFERENCES account_team(id);

ALTER TABLE billing_wallet_entry
    ADD CONSTRAINT billing_wallet_entry_team_id_fkey FOREIGN KEY (team_id) REFERENCES billing_wallet(team_id);

ALTER TABLE ONLY billing_wallet
    ADD CONSTRAINT billing_wallet_team_id_fkey FOREIGN KEY (team_id) REFERENCES account_team(id);

ALTER TABLE ONLY catalog_endpoint
    ADD CONSTRAINT catalog_endpoint_model_id_fkey FOREIGN KEY (model_id) REFERENCES catalog_model(id);

ALTER TABLE ONLY catalog_endpoint
    ADD CONSTRAINT catalog_endpoint_provider_id_fkey FOREIGN KEY (provider_id) REFERENCES catalog_provider(id);

ALTER TABLE ONLY catalog_model
    ADD CONSTRAINT catalog_model_vendor_id_fkey FOREIGN KEY (vendor_id) REFERENCES catalog_vendor(id);

ALTER TABLE ONLY catalog_prepaid_batch_grant
    ADD CONSTRAINT catalog_prepaid_batch_grant_public_model_endpoint_id_fkey FOREIGN KEY (public_model, endpoint_id) REFERENCES catalog_publication_endpoint(public_model, endpoint_id);

ALTER TABLE ONLY catalog_prepaid_batch_grant
    ADD CONSTRAINT catalog_prepaid_batch_grant_team_id_fkey FOREIGN KEY (team_id) REFERENCES account_team(id);

ALTER TABLE ONLY catalog_publication_endpoint
    ADD CONSTRAINT catalog_publication_endpoint_endpoint_id_model_id_fkey FOREIGN KEY (endpoint_id, model_id) REFERENCES catalog_endpoint(id, model_id);

ALTER TABLE ONLY catalog_publication_endpoint
    ADD CONSTRAINT catalog_publication_endpoint_public_model_fkey FOREIGN KEY (public_model) REFERENCES catalog_publication(public_model);

ALTER TABLE ONLY catalog_publication
    ADD CONSTRAINT catalog_publication_model_id_fkey FOREIGN KEY (model_id) REFERENCES catalog_model(id);

ALTER TABLE customer_concurrency_lease
    ADD CONSTRAINT customer_concurrency_lease_rule_id_fkey FOREIGN KEY (rule_id) REFERENCES customer_concurrency_limit(rule_id);

ALTER TABLE ONLY customer_concurrency_limit
    ADD CONSTRAINT customer_concurrency_limit_team_id_fkey FOREIGN KEY (team_id) REFERENCES account_team(id);

ALTER TABLE ONLY inbox_recipient
    ADD CONSTRAINT inbox_recipient_campaign_id_fkey FOREIGN KEY (campaign_id) REFERENCES inbox_campaign(id);

ALTER TABLE ONLY inbox_recipient
    ADD CONSTRAINT inbox_recipient_user_id_fkey FOREIGN KEY (user_id) REFERENCES account_user(id);

ALTER TABLE ONLY batch_file_row
    ADD CONSTRAINT batch_file_row_endpoint_id_file_id_fkey FOREIGN KEY (endpoint_id, file_id) REFERENCES batch_file(endpoint_id, file_id);

ALTER TABLE ONLY media_batch
    ADD CONSTRAINT media_batch_api_key_id_fkey FOREIGN KEY (api_key_id) REFERENCES account_api_key(id);

ALTER TABLE ONLY media_batch_item
    ADD CONSTRAINT media_batch_item_batch_id_fkey FOREIGN KEY (batch_id) REFERENCES media_batch(id);

ALTER TABLE ONLY media_batch
    ADD CONSTRAINT media_batch_team_id_fkey FOREIGN KEY (team_id) REFERENCES account_team(id);

ALTER TABLE ONLY operator_account
    ADD CONSTRAINT operator_account_user_id_fkey FOREIGN KEY (user_id) REFERENCES account_user(id);

ALTER TABLE ONLY operator_system_state
    ADD CONSTRAINT operator_system_state_diagnostic_team_id_fkey FOREIGN KEY (diagnostic_team_id) REFERENCES account_team(id);

ALTER TABLE ONLY operator_system_state
    ADD CONSTRAINT operator_system_state_user_id_fkey FOREIGN KEY (user_id) REFERENCES operator_account(user_id);

ALTER TABLE ONLY pricing_endpoint_version
    ADD CONSTRAINT pricing_endpoint_version_endpoint_id_fkey FOREIGN KEY (endpoint_id) REFERENCES catalog_endpoint(id);

ALTER TABLE ONLY pricing_policy_version
    ADD CONSTRAINT pricing_policy_version_public_model_fkey FOREIGN KEY (public_model) REFERENCES catalog_publication(public_model);

ALTER TABLE ONLY pricing_team_terms
    ADD CONSTRAINT pricing_team_terms_team_id_fkey FOREIGN KEY (team_id) REFERENCES account_team(id);

ALTER TABLE provider_concurrency_grant
    ADD CONSTRAINT provider_concurrency_grant_provider_concurrency_key_fkey FOREIGN KEY (provider_concurrency_key) REFERENCES provider_concurrency(provider_concurrency_key);

-- Flyway creates its history table before applying V1.
DO $$
DECLARE
    history regclass := to_regclass(format('%I.flyway_schema_history', current_schema()));
BEGIN
    IF history IS NOT NULL THEN
        EXECUTE format('ALTER TABLE %s
            ADD COLUMN create_time timestamptz NOT NULL DEFAULT statement_timestamp(),
            ADD COLUMN last_update_time timestamptz NOT NULL DEFAULT statement_timestamp(),
            ADD COLUMN deleted boolean NOT NULL DEFAULT false', history);
        EXECUTE format('UPDATE %s SET create_time=installed_on, last_update_time=installed_on', history);
    END IF;
END;
$$;

-- Installation defaults. The factory model directory is loaded in the V1 transaction.
-- Use the same UTC bounds for fresh databases, hourly maintenance and importing a historical month.
CREATE FUNCTION prepare_history_month(parent_name text, day date) RETURNS void LANGUAGE plpgsql AS $$
DECLARE
    first_day date := date_trunc('month', day::timestamp)::date;
    child text := parent_name || '_m_' || to_char(first_day,'YYYYMM');
BEGIN
    IF parent_name NOT IN ('operator_audit','directory_sync_run') THEN RAISE EXCEPTION 'Unknown history parent'; END IF;
    IF EXISTS (SELECT FROM pg_inherits WHERE inhparent=parent_name::regclass AND inhrelid=to_regclass(child)) THEN RETURN; END IF;
    -- Two Controls can see the same missing child. Creation and retirement share the parent's advisory lock.
    PERFORM pg_advisory_xact_lock(parent_name::regclass::oid::bigint);
    IF NOT EXISTS (SELECT FROM pg_inherits WHERE inhparent=parent_name::regclass AND inhrelid=to_regclass(child)) THEN
        EXECUTE format('CREATE TABLE %I PARTITION OF %I FOR VALUES FROM (%L) TO (%L)', child, parent_name,
                       first_day::timestamp AT TIME ZONE 'UTC', (first_day + interval '1 month') AT TIME ZONE 'UTC');
    END IF;
END;
$$;

CREATE FUNCTION prepare_operator_audit_month(day date) RETURNS void LANGUAGE sql AS $$
    SELECT prepare_history_month('operator_audit',day)
$$;

SELECT prepare_history_month(parent_name,(date_trunc('month',statement_timestamp() AT TIME ZONE 'UTC') + n * interval '1 month')::date)
FROM (VALUES ('operator_audit'),('directory_sync_run')) AS families(parent_name) CROSS JOIN generate_series(0,2) n;

INSERT INTO catalog_global_policy(id,revision) VALUES (1,1);

-- The HMAC key mixes two independent random suffixes. It is not a time-ordered identifier.
INSERT INTO system_config(config_key,value) VALUES
    ('credential_keys','{}'),
    ('site',jsonb_build_object('baseUrl','/gateway/',
        'probeKey',substr(encode(sha256(uuid_send(gateway_uuid_v7()) || uuid_send(gateway_uuid_v7())),'hex'),1,32)::uuid,
        'additionalKeyHeaders','[]'::jsonb,'defaultPersonalModels','[]'::jsonb,'externalDashboards','[]'::jsonb,
        'siteName','AI Gateway','siteSubtitle','','logoUrl','','faviconUrl','','footerText','','termsUrl','','privacyUrl','','supportUrl','')),
    ('turnstile','{"enabled":false,"siteKey":"","protectSignup":true,"protectPasswordReset":true,"protectCheckin":true,
        "allowedHostnames":[],"secretVersion":"","secretCiphertext":"","secretMask":"","secretKeyCheck":""}'),
    ('referral_policy','{"enabled":false,"mode":"first_recharge","rate":0,"perOrderCap":-1,"lifetimeCap":-1}'),
    ('checkin_policy','{"enabled":false,"currency":"CNY","minAmount":1,"maxAmount":1}');

INSERT INTO alert_rule(id,severity,threshold,secondary_threshold) VALUES
    ('rule-runway','warn',3,DEFAULT),('rule-margin','danger',0,DEFAULT),('rule-5xx','danger',1,DEFAULT),
    ('rule-hold','warn',15,DEFAULT),('rule-report','warn',300,DEFAULT),('rule-netty','danger',48,15),
    ('rule-provider-credential','danger',0,DEFAULT),('rule-provider-billing','danger',0,DEFAULT),('rule-provider-permission','warn',0,DEFAULT);

INSERT INTO alert_rule(id,enabled,severity,threshold) VALUES ('rule-batch-timeout',true,'warn',0);
INSERT INTO alert_rule(id,enabled,severity,threshold) VALUES ('rule-media-timeout',true,'warn',0);

WITH portal AS (
    INSERT INTO account_user(id,login,password_hash) VALUES(gateway_uuid_v7(),'admin','') RETURNING id
), first_operator AS (
    INSERT INTO operator_account(user_id,login,password_hash,permissions)
    SELECT id,'admin','',ARRAY['security','accounts','catalog','pricing','finance','audit','operations'] FROM portal
    RETURNING user_id
), test_team AS (
    INSERT INTO account_team(id,name) VALUES(gateway_uuid_v7(),'Operator diagnostics') RETURNING id
), wallet AS (
    INSERT INTO billing_wallet(team_id,currency) SELECT id,'CNY' FROM test_team
), binding AS (
    INSERT INTO operator_system_state(singleton,user_id,diagnostic_team_id)
    SELECT true,user_id,id FROM first_operator CROSS JOIN test_team RETURNING user_id,diagnostic_team_id
), member AS (
    INSERT INTO account_member(user_id,team_id,portal_access)
    SELECT user_id,diagnostic_team_id,false FROM binding RETURNING user_id,team_id
)
INSERT INTO account_api_key(id,digest,name,user_id,team_id,diagnostic)
SELECT gateway_uuid_v7(),encode(sha256(uuid_send(gateway_uuid_v7()) || uuid_send(gateway_uuid_v7())),'hex'),'Operator diagnostics',user_id,team_id,true FROM member;

-- Only the diagnostic team exists at installation. Control appends all later versions
-- in the same transactions that manage teams, billing mode and organization membership.
INSERT INTO account_team_version(version_id,team_id,effective_at,org_path,snapshot)
SELECT gateway_uuid_v7(),t.id,clock_timestamp(),t.org_path,jsonb_build_object(
    'name',t.name,'costCenter',t.cost_center,'parentTeamId',t.parent_team_id,'orgDepth',t.org_depth,
    'billingMode',t.billing_mode,'active',true,'expiresAt',NULL,'deleted',false)
FROM account_team t JOIN operator_system_state o ON o.diagnostic_team_id=t.id;

-- Immutable channel revisions keep late, verified callbacks tied to their original merchant configuration.
CREATE TABLE payment_channel (
    channel VARCHAR(16) NOT NULL DEFAULT '' CHECK (channel IN ('epay','stripe','creem')),
    version BIGINT NOT NULL DEFAULT 0 CHECK (version >= 0),
    config JSONB NOT NULL DEFAULT '{}',
    create_time TIMESTAMPTZ NOT NULL DEFAULT statement_timestamp(),
    last_update_time TIMESTAMPTZ NOT NULL DEFAULT statement_timestamp(),
    deleted BOOLEAN NOT NULL DEFAULT false,
    PRIMARY KEY (channel,version)
);
INSERT INTO payment_channel(channel) VALUES ('epay'),('stripe'),('creem');
