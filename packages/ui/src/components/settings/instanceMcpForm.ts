/** task-1494：注册 / 编辑共用表单的提交载荷（与 CP `InstanceMcpServerUpsert` 对齐）。 */
export interface InstanceMcpFormPayload {
    name: string;
    transport: string;
    url: string;
    command?: string;
    args?: string[];
    cwd?: string;
    toolAllowlist: string[];
    enabled: boolean;
    /** `""` = 解绑；`undefined` = 不引用（仅新建时省略键）。 */
    credentialId?: string;
}
