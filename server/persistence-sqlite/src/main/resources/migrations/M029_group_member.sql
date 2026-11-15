-- M029 · GroupMember（群成员资格独立授权表 / FR-GRP-003 / 006 / 附表 F / T-P6-01）
--
-- 群成员资格是**独立授权表**（附录 F 明列），不从 conversation 行的两列派生：这是
-- 「被移除成员立即停止新群消息投递」（FR-GRP-006 / AC-20）可以被精确判定的唯一方式。
--
-- 设计要点：
-- - 一行 = 一个账号在一个群里的成员状态（唯一约束 (conversation_id, account_id)）；
-- - status 三态：active=在群；left=主动退出；removed=被移出。**只有 active 算成员**，
--   判定唯一事实源是 GroupMemberService.activeMemberIds / isActiveMember（D-A-094）；
-- - 加入 / 退出 / 移除记录：joined_at / left_at / removed_at / removed_by 与
--   status 同事务写入（FR-GRP-003「加入 / 退出 / 移除记录」）；行永不删除，重新加入
--   复用同一行（清空 left_at / removed_at 并刷新 joined_at），历史处置可追溯；
-- - role：owner / admin / member（FR-GRP-003「成员角色」）。角色不参与消息能力判定
--   （群内不设发言配额与自动阻断 FR-GRP-007），只决定群管理动作（T-P6-02 的领域守卫）；
-- - 账号类型不进入本表（FR-CON-006 / H02 / SEC-023 同口径）：真人与 AI 成员同一行结构、
--   同一授权判定。
-- 回滚说明（R30）：如需回滚，由新迁移执行 DROP TABLE group_member;（成员资格与处置
--   历史随之丢失，群消息保留但不再有成员授权）。

CREATE TABLE group_member (
    conversation_id TEXT    NOT NULL
        REFERENCES group_conversation (conversation_id),
    account_id      TEXT    NOT NULL
        REFERENCES account (account_id)
        CHECK (account_id GLOB
            '[0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f]-[0-9a-f][0-9a-f][0-9a-f][0-9a-f]-7[0-9a-f][0-9a-f][0-9a-f]-[89ab][0-9a-f][0-9a-f][0-9a-f]-[0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f]'),
    role            TEXT    NOT NULL DEFAULT 'member'
        CHECK (role IN ('owner', 'admin', 'member')),
    status          TEXT    NOT NULL DEFAULT 'active'
        CHECK (status IN ('active', 'left', 'removed')),
    joined_at       TEXT    NOT NULL CHECK (joined_at GLOB
            '[0-9][0-9][0-9][0-9]-[0-9][0-9]-[0-9][0-9]T[0-9][0-9]:[0-9][0-9]:[0-9][0-9].[0-9][0-9][0-9]Z'),
    -- 退出 / 移除时间与状态必须一致（active 行不得带退出痕迹；非 active 行必须带）
    left_at         TEXT    CHECK (left_at IS NULL OR left_at GLOB
            '[0-9][0-9][0-9][0-9]-[0-9][0-9]-[0-9][0-9]T[0-9][0-9]:[0-9][0-9]:[0-9][0-9].[0-9][0-9][0-9]Z'),
    removed_at      TEXT    CHECK (removed_at IS NULL OR removed_at GLOB
            '[0-9][0-9][0-9][0-9]-[0-9][0-9]-[0-9][0-9]T[0-9][0-9]:[0-9][0-9]:[0-9][0-9].[0-9][0-9][0-9]Z'),
    removed_by      TEXT    REFERENCES account (account_id),
    -- 来源追溯（H06 / T-P5-01 覆盖检查）：加入 / 退出 / 移出都由某个凭证发起，恒有来源
    source          TEXT    NOT NULL CHECK (source IN ('app', 'agent', 'web', 'admin')),
    credential_id   TEXT,
    created_at      TEXT    NOT NULL CHECK (created_at GLOB
            '[0-9][0-9][0-9][0-9]-[0-9][0-9]-[0-9][0-9]T[0-9][0-9]:[0-9][0-9]:[0-9][0-9].[0-9][0-9][0-9]Z'),
    updated_at      TEXT    NOT NULL CHECK (updated_at GLOB
            '[0-9][0-9][0-9][0-9]-[0-9][0-9]-[0-9][0-9]T[0-9][0-9]:[0-9][0-9]:[0-9][0-9].[0-9][0-9][0-9]Z'),
    row_version     INTEGER NOT NULL DEFAULT 1 CHECK (row_version >= 1),
    PRIMARY KEY (conversation_id, account_id),
    CHECK (
        (status = 'active' AND left_at IS NULL AND removed_at IS NULL AND removed_by IS NULL)
        OR (status = 'left' AND left_at IS NOT NULL AND removed_at IS NULL AND removed_by IS NULL)
        OR (status = 'removed' AND left_at IS NULL AND removed_at IS NOT NULL AND removed_by IS NOT NULL)
    )
);

-- 成员资格判定与事件接收面（activeMemberIds）共用本索引：只看 active 行
CREATE INDEX idx_group_member_active ON group_member (conversation_id, status);
-- 每账号群数上限（FR-GRP-002 / 19.2 基线 50）计数面
CREATE INDEX idx_group_member_account ON group_member (account_id, status);
