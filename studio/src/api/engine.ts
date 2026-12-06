import { stringifyAPLYaml, workflowToAPL } from '@/lib/apl/parser';
import { WorkflowFile } from '@/types';

export interface DeploymentResponse {
  status: string;
  processDefinitionId: string;
  deploymentId: string;
  version: number;
  definitionFormatVersion?: string;
  schemaType?: 'APL_NATIVE' | 'BPMN_XML';
  compatibilityProfiles?: string[];
  compatibilityReport?: Record<string, unknown>;
}

export interface DeploymentResult {
  projectId?: string;
  processKey: string;
  deploymentId: string;
  version: number;
  schemaType?: 'APL_NATIVE' | 'BPMN_XML';
}

export interface InstanceQuery {
  /** Optional ProcessStatus filter: RUNNING | COMPLETED | FAILED | SUSPENDED | CANCELLED. */
  status?: string;
  /** Optional process definition key filter. */
  processDefinitionId?: string;
  page?: number;
  size?: number;
}

export interface ProjectJob {
  id: string;
  processInstanceId: string;
  activityId: string;
  exceptionMessage?: string | null;
  retries?: number | null;
}

/** The error last reported for a job: message and the worker's redacted stack trace. */
export interface JobError {
  jobId: string;
  processInstanceId: string;
  activityId: string;
  status: string | null;
  retries: number | null;
  errorMessage: string | null;
  errorDetails: string | null;
}

export interface InstancePage {
  items: ProcessInstanceDTO[];
  page: number;
  pageSize: number;
  total: number;
  totalPages: number;
}

export interface ProcessInstanceDTO {
  projectId?: string;
  id: string;
  processDefinitionId: string;
  processDefinitionDeploymentId?: string;
  processDefinitionName?: string;
  currentActivityId?: string;
  startDate: string;
  endDate?: string;
  status: string;
  suspended?: boolean;
  startedBy?: string;
  variables: Record<string, unknown>;
  /** What this instance's agent calls cost (engine-computed); absent without agent calls. */
  agentCost?: InstanceCostDTO;
  /** Set when a call-process step of another instance started this one. */
  parentInstanceId?: string;
  parentActivityId?: string;
  rootInstanceId?: string;
}

/** Agent cost of an instance: `usd` sums priced calls; `includesUnpriced` means the real cost is higher. */
export interface InstanceCostDTO {
  usd?: number;
  promptTokens: number;
  completionTokens: number;
  includesUnpriced: boolean;
}

/** One instance related through call-process. */
export interface LineageLinkDTO {
  instanceId: string;
  processDefinitionId: string;
  status: string;
  /** The call step of the instance above that started it; absent for the root. */
  parentActivityId?: string;
  depth?: number;
  startDate?: string;
  endDate?: string;
  /** The agent that delegated to this instance (node, model, step); absent for call-process children. */
  startedByAgent?: { nodeId?: string; model?: string; step?: number; promptVersion?: string };
}

/** Where an instance sits in a call-process tree. */
export interface LineageDTO {
  instanceId: string;
  rootInstanceId: string;
  depth: number;
  /** Root first, down to the direct parent. */
  ancestors: LineageLinkDTO[];
  children: LineageLinkDTO[];
}

export interface EngineUserTaskDTO {
  id: string;
  taskDefinitionKey?: string;
  name?: string;
  assignee?: string;
  status?: 'AVAILABLE' | 'CLAIMED' | 'COMPLETED' | 'FAILED';
  startDate?: string;
  endDate?: string;
  dueDate?: string;
  candidateUsers?: string[];
  candidateGroups?: string[];
  formKey?: string;
  processInstanceId?: string;
  processDefinitionId?: string;
  processDefinitionName?: string;
  projectId?: string;
  variables?: Record<string, unknown>;
  /** Decisions a reviewer chooses from; empty for an ordinary task. */
  outcomes?: { name: string; commentRequired: boolean }[];
  /** USER for a process node's task; TOOL_APPROVAL for an agent's proposed tool call. */
  kind?: 'USER' | 'TOOL_APPROVAL';
  /** The proposed call a TOOL_APPROVAL task decides. */
  toolApproval?: ToolApprovalDTO;
}

/** A tool call an agent proposed; the decision binds to argumentsDigest. */
export interface ToolApprovalDTO {
  toolRef: string;
  server?: string;
  tool: string;
  agentActivityId: string;
  model?: string;
  attempt: number;
  sequence: number;
  argumentsDigest: string;
  /** As the evidence policy keeps it (redacted by default); null under `none` or after retention. */
  arguments?: unknown;
  payloadMode?: 'none' | 'redacted' | 'full';
  proposedAt?: string;
  state: string;
}

export interface TaskOperationResultDTO {
  taskId: string;
  status: string;
  variables?: Record<string, unknown>;
}

export interface InstanceOperationResultDTO {
  instanceId: string;
  status: string;
}

export interface ActivityInstanceDTO {
  activityId: string;
  activityName: string;
  executionId: string;
}

/** The sequence flow a token took, recorded by the engine in a FLOW_TAKEN history event (1.2+). */
export interface FlowTakenDTO {
  /** Null only for a loop's on_exhausted route, which has no sequence flow. */
  id?: string | null;
  from: string;
  to: string;
  tokenId?: string;
  /** The pass the token started at `to` when it is a loop step. */
  loopIteration?: number | null;
  /** The gateway rule that matched. */
  condition?: string;
  /** The gateway's else (default) branch was taken. */
  else?: boolean;
  /** The route that sent the token: OUTCOME, ROUTE, ERROR, TIMEOUT, LOW_CONFIDENCE, INVALID_OUTPUT, LOOP_EXHAUSTED. */
  route?: { kind: string; code?: string };
}

export interface ActivityHistoryDTO {
  id: string;
  processInstanceId: string;
  processDefinitionId: string;
  activityId?: string;
  eventType: string;
  actor: string;
  occurredAt: string;
  traceId?: string;
  details: Record<string, unknown>;
  /** For FLOW_TAKEN events: the flow taken (also in `details.flow`). */
  flow?: FlowTakenDTO | null;
}

/** Upper bound of history pages read for one instance (100 events each). */
const HISTORY_MAX_PAGES = 50;

import { config } from '@/config/runtime';
import { keycloak } from '@/auth/keycloakClient';
import { getUserFromToken } from '@/auth/keycloakClient';
import { apiError, authenticatedFetch } from '@/api/authenticatedFetch';
import type { FormSchema, FormViolation } from '@/features/inbox/formSchema';

export interface ProcessDefinitionDTO {
  projectId?: string;
  id: string;
  name: string;
  documentation?: string;
  bpmnXml?: string;
  deploymentId: string;
  version: number;
  schemaType: 'APL_NATIVE' | 'BPMN_XML';
  createdAt?: string;
}

export interface EngineInfoResponse {
  name: string;
  service: string;
  description: string;
  version: string;
  api: {
    version: string;
    openApi: string;
    swaggerUi: string;
  };
  engine: {
    standard: string;
    supportLevel: string;
    persistence: string;
  };
  health: {
    liveness: string;
    readiness: string;
  };
}

/** What stopped a token: failed work, an exhausted loop, or a message with no correlation key. */
export type IncidentKind = 'WORK_FAILED' | 'LOOP_EXHAUSTED' | 'MISSING_CORRELATION_KEY' | 'TOOL_OUTCOME_UNKNOWN';

/** An operator-visible runtime incident (`GET /v1/projects/{projectId}/incidents`). */
export interface DefinitionVersionDTO {
  version: number;
  deploymentId: string;
  checksum: string;
  schemaType: string;
  createdAt: string;
  deployedBy: string | null;
  origin: 'DEPLOY' | 'ROLLBACK' | 'INSIGHT';
  rollbackOf: number | null;
  proposalId: number | null;
  comment: string | null;
  runningInstances: number;
  current: boolean;
  /** The Git source the version was deployed from (G2); absent when it was deployed without one. */
  source?: DeploymentSourceDTO | null;
}

/** Repository, ref and commit SHA given at deployment, typically by CI. Abada never checks them against Git. */
export interface DeploymentSourceDTO {
  repository: string | null;
  ref: string | null;
  commit: string;
}

export interface VersionDiffDTO {
  from: number;
  to: number;
  identical: boolean;
  tooLarge: boolean;
  unified: string | null;
}

export interface IncidentDTO {
  id: string;
  projectId: string;
  processInstanceId: string;
  tokenId?: string | null;
  activityId: string;
  /** The engine names the kind `type`; unknown future kinds pass through as strings. */
  type: IncidentKind | string;
  message?: string | null;
  createdAt: string;
  resolvedAt?: string | null;
  resolution?: string | null;
}

/**
 * Optional retry body. `model` reruns failed agent work on another allowed
 * model for this task only and needs a `reason`; the engine rejects it for
 * any other incident.
 */
/**
 * Optional retry body: another allowed model (with a reason) for failed agent
 * work, or, required for TOOL_OUTCOME_UNKNOWN, whether the interrupted write happened.
 */
export interface IncidentRetryRequest {
  model?: string;
  reason?: string;
  toolOutcome?: 'PERFORMED' | 'NOT_PERFORMED';
}

/** Liveness and incident record for one external worker topic in a project. */
export interface WorkerHealthDTO {
  projectId: string;
  principalId: string;
  principalUsername: string;
  topic: string;
  bound: boolean;
  status: 'ONLINE' | 'ERROR' | 'OFFLINE';
  lastSeenAt?: string | null;
  lastSuccessAt?: string | null;
  lastErrorAt?: string | null;
  lastErrorMessage?: string | null;
  consecutiveFailures: number;
  lastWorkerId?: string | null;
}

/** A task's form as the engine serves it: `pinned` is false for the project's current, unenforced form. */
export interface TaskFormDTO {
  formKey: string;
  pinned: boolean;
  revision?: number;
  schema: FormSchema;
}

/** A completion the task's pinned form refused (422 FORM_INVALID); nothing was committed. */
export class FormRejectedError extends Error {
  constructor(message: string, readonly violations: FormViolation[]) {
    super(message);
    this.name = 'FormRejectedError';
  }
}

async function taskCommandError(res: Response, fallback: string): Promise<Error> {
  const body = await res.json().catch(() => null) as
    { message?: string; code?: string; details?: { violations?: FormViolation[] } } | null;
  if (res.status === 422 && body?.code === 'FORM_INVALID' && Array.isArray(body.details?.violations)) {
    return new FormRejectedError('The engine refused some form values; fix the highlighted fields', body.details.violations);
  }
  return new Error(body?.message || fallback);
}

export class EngineAPI {
  private static readonly BASE_URL = `${config.apiUrl}/v1`;

  private static getHeaders(isFormData = false): HeadersInit {
    const headers: HeadersInit = {};
    if (!isFormData) {
      headers['Content-Type'] = 'application/json';
    }
    return headers;
  }

  /**
   * Retrieves public service metadata and discovery links from the engine.
   */
  static async getInfo(): Promise<EngineInfoResponse> {
    const res = await authenticatedFetch(`${this.BASE_URL}/info`, {
      headers: this.getHeaders(),
    });
    if (!res.ok) {
      throw new Error(`Failed to fetch engine info: ${res.statusText}`);
    }
    return res.json();
  }

  /**
   * Deploys a WorkflowFile to the Abada Engine.
   * Deploys the canonical abada.io/v1 APL YAML directly. Studio never uses an
   * XML round-trip for authored or imported-and-converted workflows.
   */
  static async deployWorkflow(workflow: WorkflowFile): Promise<DeploymentResult> {
    const apl = workflowToAPL(workflow);
    const aplYaml = stringifyAPLYaml(apl);

    const formData = new FormData();
    const blob = new Blob([aplYaml], { type: 'application/yaml' });
    formData.append('file', blob, `${workflow.name || 'process'}.apl.yaml`);
    formData.append('strict', 'true');

    const res = await authenticatedFetch(`${this.BASE_URL}/processes/deploy`, {
      method: 'POST',
      headers: this.getHeaders(true),
      body: formData,
    });

    if (!res.ok) {
      const text = await res.text();
      throw new Error(`Deployment failed: ${res.statusText} - ${text}`);
    }

    const deployed = await res.json() as DeploymentResponse;
    return {
      processKey: deployed.processDefinitionId,
      deploymentId: deployed.deploymentId,
      version: deployed.version,
      schemaType: deployed.schemaType,
    };
  }

  /**
   * Gets a page of process instances, optionally filtered by status and/or
   * process definition. Reads the engine pagination headers so consumers get
   * accurate totals for KPIs and infinite scroll.
   */
  static async getInstances(projectId?: string, query: InstanceQuery = {}): Promise<InstancePage> {
    const params = new URLSearchParams();
    if (query.status) params.set('status', query.status);
    if (query.processDefinitionId) params.set('processDefinitionId', query.processDefinitionId);
    params.set('page', String(query.page ?? 0));
    params.set('size', String(query.size ?? 50));
    const path = projectId
      ? `/projects/${projectId}/instances?${params}`
      : `/processes/instances?${params}`;
    const res = await authenticatedFetch(`${this.BASE_URL}${path}`, {
      headers: this.getHeaders(),
    });
    if (!res.ok) {
      throw new Error(`Failed to fetch instances: ${res.statusText}`);
    }
    const items = await res.json() as ProcessInstanceDTO[];
    const header = (name: string): number => {
      const value = res.headers.get(name);
      return value === null || Number.isNaN(Number(value)) ? 0 : Number(value);
    };
    return {
      items,
      page: header('X-Page'),
      pageSize: header('X-Page-Size') || items.length,
      total: header('X-Total-Count'),
      totalPages: header('X-Total-Pages'),
    };
  }

  /** Lists every deployed process definition (one row per version) in a project. */
  static async getProcessDefinitions(projectId: string): Promise<ProcessDefinitionDTO[]> {
    const res = await authenticatedFetch(
      `${this.BASE_URL}/projects/${projectId}/processes?size=100`,
      { headers: this.getHeaders() },
    );
    if (!res.ok) throw new Error(`Failed to fetch process definitions: ${res.statusText}`);
    return res.json();
  }

  /** Reads the typed variable map of a process instance. */
  static async getInstanceVariables(instanceId: string, projectId: string): Promise<Record<string, unknown>> {
    const res = await authenticatedFetch(
      `${this.BASE_URL}/projects/${projectId}/instances/${encodeURIComponent(instanceId)}/variables`,
      { headers: this.getHeaders() },
    );
    if (!res.ok) throw new Error(`Failed to fetch instance variables: ${res.statusText}`);
    return res.json();
  }

  /** Cancels a process instance (terminal state) with an audit reason. */
  static async cancelInstance(instanceId: string, projectId: string, reason = 'Cancelled from Studio'): Promise<void> {
    const res = await authenticatedFetch(
      `${this.BASE_URL}/projects/${projectId}/instances/${encodeURIComponent(instanceId)}`,
      { method: 'DELETE', headers: this.getHeaders(), body: JSON.stringify({ reason }) },
    );
    if (!res.ok) throw new Error(`Failed to cancel instance: ${res.statusText}`);
  }

  /**
   * Lists external-task jobs (incidents) in a project — failed or in-flight
   * durable jobs with retry counters and error messages.
   */
  static async getJobs(projectId: string, active = true): Promise<ProjectJob[]> {
    const res = await authenticatedFetch(
      `${this.BASE_URL}/projects/${projectId}/jobs?active=${active}&size=100`,
      { headers: this.getHeaders() },
    );
    if (!res.ok) throw new Error(`Failed to fetch jobs: ${res.statusText}`);
    // The engine names the id `jobId`.
    const jobs = await res.json() as (ProjectJob & { jobId?: string })[];
    return jobs.map(({ jobId, ...job }) => ({ ...job, id: job.id ?? jobId ?? '' }));
  }

  /** Message and stack trace last reported for a job, also while it is still retrying. */
  static async getJobError(projectId: string, jobId: string): Promise<JobError> {
    const res = await authenticatedFetch(
      `${this.BASE_URL}/projects/${projectId}/jobs/${encodeURIComponent(jobId)}/error`,
      { headers: this.getHeaders() },
    );
    if (!res.ok) throw new Error(res.status === 404 ? 'No error details are available for this job.' : `Failed to fetch error details: ${res.statusText}`);
    return res.json();
  }

  /** Sets the retry counter for a failed job, returning it to the OPEN queue. */
  static async retryJob(projectId: string, jobId: string, retries: number): Promise<void> {
    const res = await authenticatedFetch(
      `${this.BASE_URL}/projects/${projectId}/jobs/${encodeURIComponent(jobId)}/retries`,
      { method: 'POST', headers: this.getHeaders(), body: JSON.stringify({ retries }) },
    );
    if (!res.ok) throw new Error(`Failed to retry job: ${res.statusText}`);
  }

  /** Lists a project's incidents, newest first; open ones only by default. */
  static async getLineage(projectId: string, instanceId: string): Promise<LineageDTO> {
    const res = await authenticatedFetch(
      `${this.BASE_URL}/projects/${projectId}/instances/${encodeURIComponent(instanceId)}/lineage`,
      { headers: this.getHeaders() },
    );
    if (!res.ok) throw await apiError(res);
    return res.json();
  }

  /** Version history of a process, newest first (E16). */
  static async getVersions(projectId: string, processKey: string): Promise<DefinitionVersionDTO[]> {
    const res = await authenticatedFetch(
      `${this.BASE_URL}/projects/${projectId}/processes/${encodeURIComponent(processKey)}/versions`,
      { headers: this.getHeaders() },
    );
    if (!res.ok) throw await apiError(res);
    return res.json();
  }

  /** Unified source diff between two versions. */
  static async getVersionDiff(projectId: string, processKey: string, from: number, to: number): Promise<VersionDiffDTO> {
    const res = await authenticatedFetch(
      `${this.BASE_URL}/projects/${projectId}/processes/${encodeURIComponent(processKey)}/versions/${from}/diff/${to}`,
      { headers: this.getHeaders() },
    );
    if (!res.ok) throw await apiError(res);
    return res.json();
  }

  /** Deploys an earlier version's source as the next version; running instances are untouched. */
  static async rollbackProcess(projectId: string, processKey: string, version: number, comment: string,
    expectedLatest?: number): Promise<ProcessDefinitionDTO> {
    const res = await authenticatedFetch(
      `${this.BASE_URL}/projects/${projectId}/processes/${encodeURIComponent(processKey)}/versions/${version}/rollback`,
      { method: 'POST', headers: this.getHeaders(), body: JSON.stringify({ comment, expectedLatest }) },
    );
    if (!res.ok) throw await apiError(res);
    return res.json();
  }

  /** A project's incidents, newest first; `processInstanceId` narrows them to one instance. */
  static async getIncidents(projectId: string, open = true, processInstanceId?: string): Promise<IncidentDTO[]> {
    const instance = processInstanceId ? `&processInstanceId=${encodeURIComponent(processInstanceId)}` : '';
    const res = await authenticatedFetch(
      `${this.BASE_URL}/projects/${projectId}/incidents?open=${open}&size=100${instance}`,
      { headers: this.getHeaders() },
    );
    if (!res.ok) throw await apiError(res);
    return res.json();
  }

  /**
   * Retries an open incident: the stopped token restarts, or failed work is
   * reopened with a fresh attempt budget, optionally on another model. Project
   * operators and owners only. Each call carries its own idempotency key
   * (when the browser can mint one) so a resent request cannot retry twice.
   */
  static async retryIncident(projectId: string, incidentId: string, override?: IncidentRetryRequest): Promise<void> {
    const res = await authenticatedFetch(
      `${this.BASE_URL}/projects/${projectId}/incidents/${encodeURIComponent(incidentId)}/retry`,
      {
        method: 'POST',
        headers: {
          ...this.getHeaders(),
          ...(typeof crypto?.randomUUID === 'function' ? { 'Idempotency-Key': crypto.randomUUID() } : {}),
        },
        body: override ? JSON.stringify(override) : undefined,
      },
    );
    if (!res.ok) throw await apiError(res);
  }

  /**
   * Lists the liveness and incident state of every bound (or attempted)
   * external worker/topic in a project — heartbeat, status and the recent
   * rejection errors that otherwise only appear in worker container logs.
   */
  static async getWorkerHealth(projectId: string): Promise<WorkerHealthDTO[]> {
    const res = await authenticatedFetch(
      `${this.BASE_URL}/projects/${projectId}/workers/health`,
      { headers: this.getHeaders() },
    );
    if (!res.ok) throw new Error(`Failed to fetch worker health: ${res.statusText}`);
    return res.json();
  }

  /** Suspends or resumes a process instance. */
  static async setInstanceSuspension(instanceId: string, projectId: string, suspended: boolean): Promise<void> {
    const res = await authenticatedFetch(
      `${this.BASE_URL}/projects/${projectId}/instances/${encodeURIComponent(instanceId)}/suspension`,
      { method: 'PUT', headers: this.getHeaders(), body: JSON.stringify({ suspended }) },
    );
    if (!res.ok) throw new Error(`Failed to update instance suspension: ${res.statusText}`);
  }

  /**
   * Starts a new process instance using the authenticated user's identity.
   */
  static async startProcess(processId: string, variables: Record<string, unknown> = {}, projectId?: string): Promise<{ processInstanceId: string }> {
    const username = getUserFromToken(keycloak.tokenParsed)?.username || 'studio_user';
    const path = projectId
      ? `/projects/${projectId}/processes/${encodeURIComponent(processId)}/start`
      : `/processes/start?processId=${encodeURIComponent(processId)}&username=${encodeURIComponent(username)}`;
    const res = await authenticatedFetch(`${this.BASE_URL}${path}`, {
      method: 'POST',
      headers: this.getHeaders(),
      body: JSON.stringify(variables)
    });
    if (!res.ok) {
      const body = await res.json().catch(() => null);
      const message = body?.message || res.statusText;
      throw new Error(message);
    }
    return res.json();
  }

  /**
   * Retrieves a single process instance with its live status and variables.
   */
  static async getInstance(instanceId: string, projectId?: string): Promise<ProcessInstanceDTO> {
    const path = projectId
      ? `/projects/${projectId}/instances/${encodeURIComponent(instanceId)}`
      : `/processes/instances/${encodeURIComponent(instanceId)}`;
    const res = await authenticatedFetch(`${this.BASE_URL}${path}`, {
      headers: this.getHeaders(),
    });
    if (!res.ok) {
      throw new Error(`Failed to fetch instance: ${res.statusText}`);
    }
    return res.json();
  }

  static async getActivityInstances(instanceId: string, projectId: string): Promise<ActivityInstanceDTO[]> {
    const res = await authenticatedFetch(
      `${this.BASE_URL}/projects/${projectId}/instances/${encodeURIComponent(instanceId)}/activity-instances`,
      { headers: this.getHeaders() }
    );
    if (!res.ok) throw new Error(`Failed to fetch active activities: ${res.statusText}`);
    const tree = await res.json() as { childActivityInstances?: ActivityInstanceDTO[] };
    return tree.childActivityInstances || [];
  }

  /**
   * The instance's whole history, oldest first: every page is read (up to
   * HISTORY_MAX_PAGES), since the path taken is rebuilt from all of it.
   */
  static async getInstanceHistory(instanceId: string, projectId: string): Promise<ActivityHistoryDTO[]> {
    const page = async (index: number) => {
      const res = await authenticatedFetch(
        `${this.BASE_URL}/projects/${projectId}/instances/${encodeURIComponent(instanceId)}/history?size=100&page=${index}`,
        { headers: this.getHeaders() }
      );
      if (!res.ok) throw new Error(`Failed to fetch instance history: ${res.statusText}`);
      return res;
    };
    const first = await page(0);
    const events = await first.json() as ActivityHistoryDTO[];
    const pages = Math.min(Number(first.headers?.get?.('X-Total-Pages')) || 1, HISTORY_MAX_PAGES);
    if (pages <= 1) return events;
    const rest = await Promise.all(Array.from({ length: pages - 1 }, (_, index) =>
      page(index + 1).then((res) => res.json() as Promise<ActivityHistoryDTO[]>)));
    return [...events, ...rest.flat()];
  }

  static async getDefinitionForInstance(
    instance: ProcessInstanceDTO,
    projectId: string
  ): Promise<ProcessDefinitionDTO | null> {
    const res = await authenticatedFetch(
      `${this.BASE_URL}/projects/${projectId}/processes?key=${encodeURIComponent(instance.processDefinitionId)}&size=100`,
      { headers: this.getHeaders() }
    );
    if (!res.ok) throw new Error(`Failed to fetch process definition: ${res.statusText}`);
    const definitions = await res.json() as ProcessDefinitionDTO[];
    if (instance.processDefinitionDeploymentId) {
      return definitions.find((definition) =>
        definition.deploymentId === instance.processDefinitionDeploymentId) || null;
    }
    return definitions[0] || null;
  }

  /**
   * Finds an already-deployed process definition by its process key, or null.
   */
  static async findProcessDefinition(processKey: string, projectId?: string): Promise<ProcessDefinitionDTO | null> {
    const path = projectId ? `/projects/${projectId}/processes?key=${encodeURIComponent(processKey)}`
      : `/processes?key=${encodeURIComponent(processKey)}`;
    const res = await authenticatedFetch(`${this.BASE_URL}${path}`, {
      headers: this.getHeaders(),
    });
    if (!res.ok) {
      throw new Error(`Failed to fetch process definitions: ${res.statusText}`);
    }
    const definitions: ProcessDefinitionDTO[] = await res.json();
    return definitions.find((d) => d.id === processKey) || null;
  }

  /**
   * Retrieves tasks, optionally filtered by status. With a projectId the
   * project-scoped list is used; without one all tasks visible to the current
   * user across projects are returned.
   */
  static async getTasks(status?: string, projectId?: string): Promise<EngineUserTaskDTO[]> {
    const base = projectId ? `${this.BASE_URL}/projects/${projectId}/tasks` : `${this.BASE_URL}/tasks/mine`;
    const url = status && status !== 'all' ? `${base}?status=${encodeURIComponent(status)}` : base;
    const res = await authenticatedFetch(url, { headers: this.getHeaders() });
    if (!res.ok) throw new Error(`Failed to fetch tasks: ${res.statusText}`);
    return res.json();
  }

  /**
   * One page of the project tasks the caller may see, with the engine's total
   * (the engine never lists tasks outside the caller's users and groups).
   */
  static async getTaskPage(projectId: string, status: string, size = 100): Promise<{ items: EngineUserTaskDTO[]; total: number }> {
    const res = await authenticatedFetch(
      `${this.BASE_URL}/projects/${projectId}/tasks?status=${encodeURIComponent(status)}&page=0&size=${size}`,
      { headers: this.getHeaders() },
    );
    if (!res.ok) throw new Error(`Failed to fetch tasks: ${res.statusText}`);
    const items = await res.json() as EngineUserTaskDTO[];
    const total = Number(res.headers.get('X-Total-Count'));
    return { items, total: Number.isFinite(total) && res.headers.has('X-Total-Count') ? total : items.length };
  }

  static async getTaskDetail(taskId: string, projectId: string): Promise<EngineUserTaskDTO> {
    const res = await authenticatedFetch(
      `${this.BASE_URL}/projects/${projectId}/tasks/${encodeURIComponent(taskId)}`,
      { headers: this.getHeaders() },
    );
    if (!res.ok) throw new Error(`Failed to fetch task: ${res.statusText}`);
    return res.json();
  }

  /** The form the engine enforces for this task (pinned at deploy), or the project's current one; null when none. */
  static async getTaskForm(taskId: string, projectId: string): Promise<TaskFormDTO | null> {
    const res = await authenticatedFetch(
      `${this.BASE_URL}/projects/${projectId}/tasks/${encodeURIComponent(taskId)}/form`,
      { headers: this.getHeaders() },
    );
    if (res.status === 404) return null;
    if (!res.ok) throw new Error(`Failed to load the task form: ${res.statusText}`);
    return res.json();
  }

  static async claimTask(taskId: string, projectId: string): Promise<TaskOperationResultDTO> {
    const res = await authenticatedFetch(
      `${this.BASE_URL}/projects/${projectId}/tasks/${encodeURIComponent(taskId)}/claim`,
      { method: 'POST', headers: this.getHeaders() },
    );
    if (!res.ok) throw new Error(`Failed to claim task: ${res.statusText}`);
    return res.json();
  }

  static async unclaimTask(taskId: string, projectId: string): Promise<TaskOperationResultDTO> {
    const res = await authenticatedFetch(
      `${this.BASE_URL}/projects/${projectId}/tasks/${encodeURIComponent(taskId)}/unclaim`,
      { method: 'POST', headers: this.getHeaders() },
    );
    if (!res.ok) throw new Error(`Failed to unclaim task: ${res.statusText}`);
    return res.json();
  }

  static async failTask(taskId: string, projectId: string): Promise<TaskOperationResultDTO> {
    const res = await authenticatedFetch(
      `${this.BASE_URL}/projects/${projectId}/tasks/${encodeURIComponent(taskId)}/fail`,
      { method: 'POST', headers: this.getHeaders() },
    );
    if (!res.ok) throw new Error(`Failed to fail task: ${res.statusText}`);
    return res.json();
  }

  /**
   * Completes a task
   */
  static async completeTask(taskId: string, variables: Record<string, unknown> = {}, projectId?: string): Promise<TaskOperationResultDTO> {
    const path = projectId ? `/projects/${projectId}/tasks/${encodeURIComponent(taskId)}/complete`
      : `/tasks/complete?taskId=${encodeURIComponent(taskId)}`;
    const res = await authenticatedFetch(`${this.BASE_URL}${path}`, {
      method: 'POST',
      headers: this.getHeaders(),
      body: JSON.stringify(variables)
    });
    if (!res.ok) throw await taskCommandError(res, `Failed to complete task: ${res.statusText}`);
    return res.json();
  }

  /**
   * Submits a reviewer's decision on a task that declares outcomes. The engine
   * checks the outcome and any required comment.
   */
  static async decideTask(
    taskId: string,
    decision: { outcome: string; comment?: string; variables?: Record<string, unknown> },
    projectId?: string,
  ): Promise<TaskOperationResultDTO> {
    const path = projectId ? `/projects/${projectId}/tasks/${encodeURIComponent(taskId)}/decision`
      : `/tasks/${encodeURIComponent(taskId)}/decision`;
    const res = await authenticatedFetch(`${this.BASE_URL}${path}`, {
      method: 'POST',
      headers: this.getHeaders(),
      body: JSON.stringify(decision)
    });
    if (!res.ok) throw await taskCommandError(res, `Failed to submit the decision: ${res.statusText}`);
    return res.json();
  }

  /**
   * Fails a process instance
   */
  static async failInstance(instanceId: string, projectId?: string): Promise<InstanceOperationResultDTO> {
    const path = projectId ? `/projects/${projectId}/instances/${encodeURIComponent(instanceId)}/fail`
      : `/processes/instance/${encodeURIComponent(instanceId)}/fail`;
    const res = await authenticatedFetch(`${this.BASE_URL}${path}`, {
      method: 'POST',
      headers: this.getHeaders(),
    });
    if (!res.ok) throw new Error(`Failed to fail instance: ${res.statusText}`);
    return res.json();
  }
}
