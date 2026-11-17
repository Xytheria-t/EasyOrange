/** AI 对话（Agent 编排）— 与后端 /api/ai/chat 协议对齐 */
export interface ChatRequest {
    question: string;
    sessionId?: string;
    /** 重新回答：跳过语义缓存查找（新回答照常回填缓存） */
    regenerate?: boolean;
}

/**
 * 引用来源（与后端 ChatSource 对齐）— type 决定前端怎么渲染。
 * 前端拿 id 去查的都是真实记录：模型在正文里写错标题，点开仍会落到真实存在的那一条。
 */
export interface ChatSource {
    /** knowledge = 平台规则引文；product = 在售商品引用，可点进商品详情 */
    type: 'knowledge' | 'product';
    /** 命中文档 ID 或商品 ID */
    id: string;
    title: string;
}

export interface ChatAnswer {
    answer: string;
    sources: ChatSource[];
    sessionId: string;
    /** 本次回答不是模型实时生成（供应商故障时复用 stale 旧回答或降级文案），UI 不应把它当作正常回答展示证据链 */
    degraded: boolean;
}

/** AI 输出反馈（反馈飞轮） */
export interface ChatFeedbackRequest {
    scope: string;
    question: string;
    answer: string;
    helpful: boolean;
    comment?: string;
    callLogId?: string;
}

/** 知识库检索命中（RAG 引用溯源） */
export interface KnowledgeHit {
    docId: string;
    title: string;
    content: string;
    score: number;
}

/** 知识库文档（管理端） */
export interface KnowledgeDoc {
    id: string;
    title: string;
    content: string;
    source: string;
    status: 'PENDING' | 'INDEXED' | 'FAILED';
    chunkCount: number;
    createTime: string;
}

/** Agent 工具循环单步（与后端 AgentStepView 对齐：step 事件载荷，前端步骤可视化） */
export interface AgentStep {
    step: number;
    tool: string;
    thought?: string;
    observation?: string;
}

/**
 * 工具循环结局（与后端 ToolLoopOutcomeView 对齐：outcome 事件载荷）。
 * `outcome` 是后端固化的标签（finished / step_limit / budget_or_deadline / decision_failed），
 * 与降级率指标的 tag 同一个来源——界面标注和监控看的是同一件事。
 */
export interface AgentLoopOutcome {
    outcome: string;
    rounds: number;
}

/** SSE 流式事件（与后端 SseEmitter 事件名对齐） */
export type ChatStreamEvent =
    | { type: 'step'; data: AgentStep }
    | { type: 'outcome'; data: AgentLoopOutcome }
    | { type: 'token'; data: string }
    | { type: 'sources'; data: ChatSource[] }
    /** data 恒为 true：事件本身即「本次回答是 stale 复用、非实时生成」的信号 */
    | { type: 'degraded'; data: true }
    | { type: 'done'; data: string }
    | { type: 'error'; data: string };
