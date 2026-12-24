/** Python 脚本注册表相关类型 (对应后端 ScriptRegistryEntry) */

/** Runtime values sent as script_params_json for a Python node. */
export type ScriptParams = Record<string, unknown>;

export interface ScriptRegistryEntry {
  id: number;
  scriptId: string;
  name: string;
  description: string;
  /** 脚本相对路径 (后端按 userId+scriptId+.py 拼接, 前端不展示) */
  scriptPath?: string;
  /** JSON 数组字符串, 如 ["gauss"] 或 ["gauss","mysql"] */
  datasources: string;
  /** 参数定义 JSON 字符串 */
  paramsSchema: string;
  /** 执行超时 (秒), 硬上限 300 */
  timeoutSeconds: number;
  enabled: number; // 0 or 1
  createdAt: string;
  updatedAt: string;
  createdBy: string;
  /** 创建人姓名; 人员信息中查不到时为空 */
  createdByName?: string;
  defaultMetricIds?: number[];
}

/** 列表视图项 (不含 paramsSchema) */
export interface ScriptRegistryListItem {
  id: number;
  scriptId: string;
  name: string;
  description: string;
  scriptPath?: string;
  datasources: string;
  timeoutSeconds: number;
  enabled: number;
  createdAt: string;
  updatedAt: string;
  createdBy: string;
  /** 创建人姓名; 人员信息中查不到时为空 */
  createdByName?: string;
  defaultMetricIds?: number[];
  /** Some deployments include the schema in registry list responses. */
  paramsSchema?: string;
}

/** 新增/编辑输入 */
export interface ScriptRegistryInput {
  scriptId: string;
  name: string;
  description: string;
  datasources: string;
  paramsSchema: string;
  timeoutSeconds: number;
  enabled?: number;
  defaultMetricIds?: number[];
}

/** params_schema 中的单条参数定义 */
export interface ParamSchemaItem {
  /** 未配置直接执行映射或本地维度字典时的表单默认值。 */
  dimensionKey?: string;
  enum?: string[];
  name: string;
  type: string; // string | int | date | boolean | int[] | string[] | date[]
  required: boolean;
  description: string;
}

export interface ScriptSourceResponse {
  scriptId: string;
  scriptPath: string;
  content: string;
  contentHash: string;
  updatedAt?: string;
}

export interface ScriptDebugRun {
  dataDate?: string;
  timeZone?: string;
  runId: string;
  scriptId: string;
  status: 'QUEUED' | 'RUNNING' | 'SUCCESS' | 'FAILED' | 'TIMEOUT' | 'CANCELLED';
  stdout: string;
  stderr: string;
  exitCode: number | null;
  elapsedMs: number | null;
  updatedAt?: string;
}

export interface ScriptDebugEvent {
  type: string;
  runId: string;
  status: ScriptDebugRun['status'];
  stdout: string;
  stderr: string;
  exitCode: number | null;
  terminalStatus?: string;
  elapsedMs: number;
}
