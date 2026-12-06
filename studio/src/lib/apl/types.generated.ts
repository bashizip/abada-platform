/* eslint-disable */
/**
 * GENERATED from engine/src/main/resources/apl/apl-v1.schema.json — do not edit.
 * Regenerate with `npm run generate:apl-types`.
 */

/**
 * This interface was referenced by `APLDocument`'s JSON-Schema
 * via the `definition` "variableName".
 */
export type VariableName = string;
/**
 * Id of a node declared in flow.nodes.
 *
 * This interface was referenced by `APLDocument`'s JSON-Schema
 * via the `definition` "nodeRef".
 */
export type NodeRef = string;
/**
 * This interface was referenced by `APLDocument`'s JSON-Schema
 * via the `definition` "node".
 */
export type APLNode =
  | APLWebhookNode
  | APLEndNode
  | APLAgentNode
  | APLEngineTaskNode
  | APLDecisionTableNode
  | APLScriptNode
  | APLApprovalGateNode
  | APLHumanInputNode
  | APLConditionNode
  | APLInclusiveNode
  | APLParallelNode
  | APLEventGatewayNode
  | APLMessageCatchNode
  | APLTimerNode
  | APLSignalNode
  | APLCallProcessNode
  | APLForEachNode;
/**
 * This interface was referenced by `APLDocument`'s JSON-Schema
 * via the `definition` "nodeId".
 */
export type NodeId = string;
/**
 * Model id; the served schema lists this engine's allowed models as an enum.
 *
 * This interface was referenced by `APLDocument`'s JSON-Schema
 * via the `definition` "agentModel".
 */
export type AgentModel = string;
/**
 * Processes the agent may start as a governed child through the engine-provided tool delegate:<process>. The engine pins the child at deployment, checks the inputs against its declared variables, the depth and, with approval: required, a person's approval; only the declared outputs come back.
 *
 * @maxItems 8
 *
 * This interface was referenced by `APLDocument`'s JSON-Schema
 * via the `definition` "delegates".
 */
export type Delegates = {
  /**
   * Key of a process deployed in this project.
   */
  process: string;
  /**
   * Child variables the agent reads back when the child completes.
   *
   * @minItems 1
   */
  outputs: string[];
  /**
   * required: a person in approvers approves each delegation first.
   */
  approval?: 'none' | 'required';
  /**
   * @minItems 1
   */
  approvers?: string[];
  /**
   * What the delegated process does; offered to the model with the tool.
   */
  description?: string;
  max_depth?: number;
}[];
/**
 * Error route: a node id, or a list of {code?, then}; at most one entry may omit code.
 *
 * This interface was referenced by `APLDocument`'s JSON-Schema
 * via the `definition` "onError".
 */
export type OnError =
  | NodeRef
  | {
      code?: string;
      then: NodeRef;
    }[];
/**
 * ISO-8601 duration accepted by java.time.Duration (PT1H, P2D).
 *
 * This interface was referenced by `APLDocument`'s JSON-Schema
 * via the `definition` "isoDuration".
 */
export type IsoDuration = string;
/**
 * This interface was referenced by `APLDocument`'s JSON-Schema
 * via the `definition` "nodeType".
 */
export type NodeType =
  | 'webhook'
  | 'end'
  | 'agent'
  | 'engine-task'
  | 'decision-table'
  | 'script'
  | 'approval-gate'
  | 'human-input'
  | 'condition'
  | 'inclusive'
  | 'parallel'
  | 'event-gateway'
  | 'message-catch'
  | 'timer'
  | 'signal'
  | 'call-process'
  | 'for-each';

/**
 * Abada Process Language (APL) abada.io/v1. Owned by the engine; Studio types are generated from it.
 */
export interface APLDocument {
  version: 'abada.io/v1';
  metadata: APLMetadata;
  flow: APLFlow;
}
export interface APLMetadata {
  /**
   * Stable process key; derived from name when omitted.
   */
  key?: string;
  name: string;
  description?: string;
  owner?: string;
  category?: string;
  /**
   * Declared instance variables (start payload and variables written by engine-task, script or human-input nodes). Enables unknown-identifier warnings.
   */
  variables?: VariableDeclaration[];
  /**
   * Business Entity this process creates (ADR-004). The entity is sealed as version 1 when the instance completes; only mapped fields enter it.
   */
  entity?: {
    /**
     * Key of an Entity Type of the project.
     */
    type: string;
    /**
     * create seals a new entity; read and change arrive with later versions.
     */
    mode?: 'create';
    /**
     * When the entity is sealed: when the instance completes.
     */
    seal_on?: 'end';
    /**
     * Entity field name to an expression over the instance variables, e.g. ${applicant.name}.
     */
    mapping: {
      [k: string]: string;
    };
  };
}
/**
 * This interface was referenced by `APLDocument`'s JSON-Schema
 * via the `definition` "variableDeclaration".
 */
export interface VariableDeclaration {
  name: VariableName;
  type?: 'string' | 'number' | 'integer' | 'boolean' | 'object' | 'list' | 'any';
  required?: boolean;
  description?: string;
  /**
   * Masked in redacted agent evidence: fields with this name and this variable's values.
   */
  sensitive?: boolean;
}
export interface APLFlow {
  entry: NodeRef;
  /**
   * @minItems 1
   */
  nodes: APLNode[];
}
/**
 * Start event; flow.entry must reference the single webhook.
 *
 * This interface was referenced by `APLDocument`'s JSON-Schema
 * via the `definition` "webhookNode".
 */
export interface APLWebhookNode {
  id: NodeId;
  type: 'webhook';
  /**
   * Human-readable node label.
   */
  description?: string;
  next?: NodeRef;
  ui?: UiPosition;
}
/**
 * Studio canvas position; ignored by the engine.
 *
 * This interface was referenced by `APLDocument`'s JSON-Schema
 * via the `definition` "uiPosition".
 */
export interface UiPosition {
  x?: number;
  y?: number;
}
/**
 * This interface was referenced by `APLDocument`'s JSON-Schema
 * via the `definition` "endNode".
 */
export interface APLEndNode {
  id: NodeId;
  type: 'end';
  /**
   * Human-readable node label.
   */
  description?: string;
  next?: never;
  ui?: UiPosition;
}
/**
 * This interface was referenced by `APLDocument`'s JSON-Schema
 * via the `definition` "agentNode".
 */
export interface APLAgentNode {
  id: NodeId;
  type: 'agent';
  /**
   * Human-readable node label.
   */
  description?: string;
  next?: NodeRef;
  profile?: 'abada.agent/v1';
  model?: AgentModel;
  /**
   * Placeholders ${path} must be variable paths.
   */
  prompt?: string;
  /**
   * Input name -> CEL expression. Omit to derive inputs from prompt placeholders.
   */
  inputs?: {
    [k: string]: string;
  };
  /**
   * Files the model reads (S15): name -> CEL expression giving a file reference or a list of them (from a file field of a human task). Default-deny: only files listed here reach a model, as images or PDF. A name cannot also be an input.
   */
  files?: {
    [k: string]: string;
  };
  /**
   * Most files one call may carry (S15); more is a typed failure, never a silent cut.
   */
  max_files?: number;
  result_variable?: VariableName;
  /**
   * JSON Schema 2020-12 the agent output must satisfy.
   */
  output_schema?: {};
  /**
   * Tools from the project's tool servers, as <server>/<tool> or { ref, policy, approvers } to tighten the server's policy or name who approves an approval_required tool. A name without a server is advisory only (deprecated).
   */
  tools?: (
    | string
    | ({
        [k: string]: unknown;
      } & {
        ref: string;
        policy?: 'read' | 'write' | 'approval_required';
        /**
         * Groups who may approve this tool's calls; overrides the tool server's approvers. approval_required tools only.
         *
         * @minItems 1
         */
        approvers?: string[];
      })
  )[];
  routes?: Routes;
  /**
   * The human-input node that reviews this agent's output and the outcome that means the answer was kept. Any other outcome counts as an override in Insight. Metadata only: it does not change routing.
   */
  reviewed_by?: {
    node: NodeId;
    accept: string;
  };
  delegates?: Delegates;
  confidence_threshold?: number;
  temperature?: number;
  /**
   * Maximum completion tokens.
   */
  max_tokens?: number;
  /**
   * Model call timeout.
   */
  timeout_ms?: number;
  /**
   * Worker attempts before the task fails.
   */
  max_attempts?: number;
  /**
   * Delay between attempts.
   */
  retry_backoff_ms?: number;
  /**
   * Models tried in order when the model before is unavailable (rate limit, quota, outage); never on invalid output or low confidence. Each must be on the engine's allowed list.
   *
   * @maxItems 3
   */
  fallback_models?: AgentModel[];
  on_low_confidence?: NodeRef;
  on_invalid_output?: NodeRef;
  on_error?: OnError;
  on_timeout?: OnTimeout;
  loop?: Loop;
  ui?: UiPosition;
  /**
   * What the step journal keeps of this agent's payloads; may only be stricter than the project policy.
   */
  evidence?: {
    payloads?: 'none' | 'redacted' | 'full';
    retention_days?: number;
  };
  /**
   * Model calls one attempt may make while using tools.
   */
  max_turns?: number;
  /**
   * Tokens the whole task may use across its attempts (default 50000 when the node binds tools).
   */
  max_tokens_total?: number;
  /**
   * Engine-computed cost the whole task may reach across its attempts; an unpriced model fails closed.
   */
  budget_usd?: number;
}
/**
 * Next steps an agent may choose from. The engine adds a required 'route' enum to the output contract, checks the choice (and its optional CEL 'when'), writes <id>_route and continues at the route's 'next'. A node with routes declares no 'next'.
 *
 * This interface was referenced by `APLDocument`'s JSON-Schema
 * via the `definition` "routes".
 */
export interface Routes {
  [k: string]: {
    next: NodeRef;
    /**
     * What this route means; the agent chooses by it.
     */
    description: string;
    /**
     * Optional CEL condition over the instance variables and the agent's result; false vetoes the route (invalid output).
     */
    when?: string;
  };
}
/**
 * Interrupting timeout boundary: if the step is not done within 'after' (ISO-8601 duration, PT1S to P365D), its work is cancelled and the flow continues at 'then'.
 *
 * This interface was referenced by `APLDocument`'s JSON-Schema
 * via the `definition` "onTimeout".
 */
export interface OnTimeout {
  after: IsoDuration;
  then: NodeRef;
}
/**
 * Bound of the loop whose back-edges return to this node. Every cycle must return to a node that declares one.
 *
 * This interface was referenced by `APLDocument`'s JSON-Schema
 * via the `definition` "loop".
 */
export interface Loop {
  /**
   * Times this node may be entered per pass of the loop; the engine exposes the current count as <id>_iteration.
   */
  max_iterations: number;
  /**
   * Id of a node declared in flow.nodes.
   */
  on_exhausted?: string;
}
/**
 * This interface was referenced by `APLDocument`'s JSON-Schema
 * via the `definition` "engineTaskNode".
 */
export interface APLEngineTaskNode {
  id: NodeId;
  type: 'engine-task';
  /**
   * Human-readable node label.
   */
  description?: string;
  next?: NodeRef;
  /**
   * External-task topic.
   */
  service: string;
  on_error?: OnError;
  on_timeout?: OnTimeout;
  loop?: Loop;
  ui?: UiPosition;
}
/**
 * This interface was referenced by `APLDocument`'s JSON-Schema
 * via the `definition` "decisionTableNode".
 */
export interface APLDecisionTableNode {
  id: NodeId;
  type: 'decision-table';
  /**
   * Human-readable node label.
   */
  description?: string;
  next?: NodeRef;
  decisionKey?: string;
  hitPolicy?: 'FIRST' | 'UNIQUE' | 'COLLECT';
  inputs?:
    | {
        name: string;
        expr?: string;
      }[]
    | {
        [k: string]: string;
      };
  rules?: {
    /**
     * CEL over the table inputs.
     */
    when?: string;
    otherwise?:
      | boolean
      | {
          then?: {
            [k: string]: string | number | boolean | null;
          };
        };
    /**
     * Output variables written to the instance.
     */
    then?: {
      [k: string]: string | number | boolean | null;
    };
  }[];
  loop?: Loop;
  ui?: UiPosition;
}
/**
 * In-transaction script; deployable only when the operator enables scripts.
 *
 * This interface was referenced by `APLDocument`'s JSON-Schema
 * via the `definition` "scriptNode".
 */
export interface APLScriptNode {
  id: NodeId;
  type: 'script';
  /**
   * Human-readable node label.
   */
  description?: string;
  next?: NodeRef;
  script: string;
  format?: string;
  loop?: Loop;
  ui?: UiPosition;
}
/**
 * @deprecated
 * Deprecated alias of human-input.
 *
 * This interface was referenced by `APLDocument`'s JSON-Schema
 * via the `definition` "approvalGateNode".
 */
export interface APLApprovalGateNode {
  id: NodeId;
  type: 'approval-gate';
  /**
   * Human-readable node label.
   */
  description?: string;
  next?: NodeRef;
  /**
   * Candidate groups allowed to claim the task.
   *
   * @minItems 1
   */
  assignees: string[];
  /**
   * Authoring hint only; the engine does not enforce serial or parallel sign-off.
   */
  mode?: 'serial' | 'parallel';
  /**
   * Service level in hours: an open task past it is escalated in place (it stays open; escalate_to groups become candidates; TASK_SLA_BREACHED is emitted).
   */
  sla_hours?: number;
  /**
   * Groups added as candidates when the task misses sla_hours (requires sla_hours).
   *
   * @minItems 1
   */
  escalate_to?: string[];
  on_error?: OnError;
  on_timeout?: OnTimeout;
  outcomes?: Outcomes;
  loop?: Loop;
  ui?: UiPosition;
}
/**
 * Decisions a reviewer chooses from. Each outcome names where the flow continues and whether a comment is required; the engine writes <id>_outcome and <id>_comment. A node with outcomes declares no 'next'.
 *
 * This interface was referenced by `APLDocument`'s JSON-Schema
 * via the `definition` "outcomes".
 */
export interface Outcomes {
  [k: string]: {
    next: NodeRef;
    /**
     * Whether this decision must carry a non-blank comment.
     */
    comment?: 'required' | 'optional';
  };
}
/**
 * This interface was referenced by `APLDocument`'s JSON-Schema
 * via the `definition` "humanInputNode".
 */
export interface APLHumanInputNode {
  id: NodeId;
  type: 'human-input';
  /**
   * Human-readable node label.
   */
  description?: string;
  next?: NodeRef;
  /**
   * Candidate groups allowed to claim the task.
   *
   * @minItems 1
   */
  assignees: string[];
  formKey?: string;
  /**
   * @deprecated
   * Deprecated alias of formKey.
   */
  formId?: string;
  /**
   * Authoring hint only; the engine does not enforce serial or parallel sign-off.
   */
  mode?: 'serial' | 'parallel';
  /**
   * Service level in hours: an open task past it is escalated in place (it stays open; escalate_to groups become candidates; TASK_SLA_BREACHED is emitted).
   */
  sla_hours?: number;
  /**
   * Deprecated alias of sla_hours.
   */
  slaHours?: number;
  /**
   * Reserved; currently has no runtime effect.
   */
  requireDoubleSignOff?: boolean;
  /**
   * Groups added as candidates when the task misses sla_hours (requires sla_hours).
   *
   * @minItems 1
   */
  escalate_to?: string[];
  on_error?: OnError;
  on_timeout?: OnTimeout;
  outcomes?: Outcomes;
  loop?: Loop;
  ui?: UiPosition;
}
/**
 * Exclusive gateway; the else rule (or the last rule) is the default route.
 *
 * This interface was referenced by `APLDocument`'s JSON-Schema
 * via the `definition` "conditionNode".
 */
export interface APLConditionNode {
  id: NodeId;
  type: 'condition';
  /**
   * Human-readable node label.
   */
  description?: string;
  next?: never;
  /**
   * @minItems 1
   */
  rules: {
    /**
     * CEL condition, usually written ${...}.
     */
    if?: string;
    /**
     * true (with then) or the target node id; marks the default route.
     */
    else?: boolean | string;
    then?: NodeRef;
  }[];
  loop?: Loop;
  ui?: UiPosition;
}
/**
 * Fork when it declares rules, join when it declares next.
 *
 * This interface was referenced by `APLDocument`'s JSON-Schema
 * via the `definition` "inclusiveNode".
 */
export interface APLInclusiveNode {
  id: NodeId;
  type: 'inclusive';
  /**
   * Human-readable node label.
   */
  description?: string;
  next?: NodeRef;
  /**
   * @minItems 1
   */
  rules?: {
    /**
     * CEL condition, usually written ${...}.
     */
    if?: string;
    /**
     * true (with then) or the target node id; marks the default route.
     */
    else?: boolean | string;
    then?: NodeRef;
  }[];
  loop?: Loop;
  ui?: UiPosition;
}
/**
 * Fork when it declares branches, join when it declares next.
 *
 * This interface was referenced by `APLDocument`'s JSON-Schema
 * via the `definition` "parallelNode".
 */
export interface APLParallelNode {
  id: NodeId;
  type: 'parallel';
  /**
   * Human-readable node label.
   */
  description?: string;
  next?: NodeRef;
  /**
   * @minItems 2
   */
  branches?: NodeRef[];
  loop?: Loop;
  ui?: UiPosition;
}
/**
 * This interface was referenced by `APLDocument`'s JSON-Schema
 * via the `definition` "eventGatewayNode".
 */
export interface APLEventGatewayNode {
  id: NodeId;
  type: 'event-gateway';
  /**
   * Human-readable node label.
   */
  description?: string;
  next?: never;
  /**
   * @minItems 2
   */
  events: APLEventGatewayChild[];
  loop?: Loop;
  ui?: UiPosition;
}
/**
 * This interface was referenced by `APLDocument`'s JSON-Schema
 * via the `definition` "eventGatewayChild".
 */
export interface APLEventGatewayChild {
  type: 'message-catch' | 'timer' | 'signal';
  description?: string;
  message?: string;
  duration?: IsoDuration;
  signal?: string;
  next: NodeRef;
}
/**
 * This interface was referenced by `APLDocument`'s JSON-Schema
 * via the `definition` "messageCatchNode".
 */
export interface APLMessageCatchNode {
  id: NodeId;
  type: 'message-catch';
  /**
   * Human-readable node label.
   */
  description?: string;
  next?: NodeRef;
  message: string;
  loop?: Loop;
  ui?: UiPosition;
}
/**
 * This interface was referenced by `APLDocument`'s JSON-Schema
 * via the `definition` "timerNode".
 */
export interface APLTimerNode {
  id: NodeId;
  type: 'timer';
  /**
   * Human-readable node label.
   */
  description?: string;
  next?: NodeRef;
  duration: IsoDuration;
  loop?: Loop;
  ui?: UiPosition;
}
/**
 * This interface was referenced by `APLDocument`'s JSON-Schema
 * via the `definition` "signalNode".
 */
export interface APLSignalNode {
  id: NodeId;
  type: 'signal';
  /**
   * Human-readable node label.
   */
  description?: string;
  next?: NodeRef;
  signal: string;
  loop?: Loop;
  ui?: UiPosition;
}
/**
 * Runs a governed child instance of another process in this project and waits for it; the child version is pinned when this definition is deployed.
 *
 * This interface was referenced by `APLDocument`'s JSON-Schema
 * via the `definition` "callProcessNode".
 */
export interface APLCallProcessNode {
  id: NodeId;
  type: 'call-process';
  /**
   * Human-readable node label.
   */
  description?: string;
  next: NodeRef;
  /**
   * Key of the process to call, in this project.
   */
  process: string;
  /**
   * Child variable to an expression evaluated on this instance's variables.
   */
  inputs?: {
    [k: string]: string | number | boolean;
  };
  /**
   * Parent variable to the child variable copied back when the child completes; nothing else returns.
   */
  outputs: {
    [k: string]: string;
  };
  /**
   * Stricter nesting limit for this call.
   */
  max_depth?: number;
  on_error?: OnError;
  on_timeout?: OnTimeout;
  loop?: Loop;
  ui?: UiPosition;
}
/**
 * Runs a governed child process once per item of a list, a bounded number at a time, and gathers one result per item into a list. An item that fails does not stop the others; the node's on_error is taken once, after every item has finished.
 *
 * This interface was referenced by `APLDocument`'s JSON-Schema
 * via the `definition` "forEachNode".
 */
export interface APLForEachNode {
  id: NodeId;
  type: 'for-each';
  /**
   * Human-readable node label.
   */
  description?: string;
  next: NodeRef;
  /**
   * Expression that evaluates, on this instance's variables, to the list to go over.
   */
  items: string;
  /**
   * Key of the process to call, in this project.
   */
  process: string;
  /**
   * The child variable that receives the current item.
   */
  item_input: string;
  /**
   * Child variable to an expression evaluated on this instance's variables.
   */
  inputs?: {
    [k: string]: string | number | boolean;
  };
  /**
   * Field of each result entry to the child variable it is copied from when that item's child completes; nothing else returns.
   */
  outputs: {
    [k: string]: string;
  };
  /**
   * Most items the list may have; a longer list fails the node before any child starts. The engine's own limit may be lower.
   */
  max_items: number;
  /**
   * Children running at once. The engine's own limit may be lower.
   */
  max_parallel?: number;
  /**
   * Variable that receives the list of results, in item order: { index, ok, outputs } or { index, ok: false, error }.
   */
  results: string;
  /**
   * Stricter nesting limit for this call.
   */
  max_depth?: number;
  on_error?: OnError;
  on_timeout?: OnTimeout;
  loop?: Loop;
  ui?: UiPosition;
}
