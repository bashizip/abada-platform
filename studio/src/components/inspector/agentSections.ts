import type { AplValidationIssue } from '@/api/apl';
import { issuesAt } from '@/lib/apl/issues';

/** The sections of an agent's editor and the APL keys whose issues each one shows. */
export const AGENT_SECTIONS = [
  { id: 'model', title: 'Model and prompt', keys: ['model', 'prompt', 'temperature'] },
  { id: 'contract', title: 'Output contract', keys: ['confidence_threshold', 'inputs', 'result_variable', 'output_schema'] },
  { id: 'files', title: 'Files', keys: ['files', 'max_files'] },
  { id: 'routing', title: 'Routing', keys: ['routes', 'on_low_confidence', 'on_invalid_output'] },
  { id: 'failures', title: 'Retries, errors and timeouts',
    keys: ['on_error', 'on_timeout', 'fallback_models', 'max_attempts', 'retry_backoff_ms', 'timeout_ms', 'max_tokens'] },
  { id: 'tools', title: 'Tools and limits', keys: ['tools', 'max_turns', 'max_tokens_total', 'budget_usd'] },
  { id: 'review', title: 'Review and delegation', keys: ['reviewed_by', 'delegates'] },
  { id: 'evidence', title: 'Evidence', keys: ['evidence'] },
] as const;

export type AgentSectionId = typeof AGENT_SECTIONS[number]['id'];

export const sectionIssues = (issues: AplValidationIssue[], id: AgentSectionId): AplValidationIssue[] =>
  AGENT_SECTIONS.find((section) => section.id === id)!.keys.flatMap((key) => issuesAt(issues, key));

/** `${path}` placeholders in a prompt, by their root name, in order of first use. */
export function promptPlaceholders(prompt: string): string[] {
  const names: string[] = [];
  for (const match of prompt.matchAll(/\$\{\s*([A-Za-z_][A-Za-z0-9_]*)[^}]*\}/g)) {
    if (!names.includes(match[1])) names.push(match[1]);
  }
  return names;
}
