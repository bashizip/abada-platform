import React from 'react';
import { act } from 'react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { PropertiesInspector } from '@/components/PropertiesInspector';
import { ToastProvider } from '@/components/ToastContext';
import { byLabel, click, render, type } from '@/test/render';
import type { WorkflowFile, WorkflowNode } from '@/types';

const base = { description: '', x: 0, y: 0 };
const agent: WorkflowNode = { ...base, id: 'draft', type: 'agent', title: 'Draft',
  agentConfig: { model: 'gemini-3.6-flash', systemPrompt: 'Summarise ${lead}.', confidenceThreshold: 0, temperature: 0.2, tools: [] } };
const task: WorkflowNode = { ...base, id: 'sync', type: 'engine-task', title: 'Sync', engineTaskConfig: { service: 'crm' } };
const workflow = {
  name: 'Lead triage', processKey: 'lead_triage', category: '', nodes: [agent, task],
  edges: [{ id: 'e1', source: 'draft', target: 'sync' }],
} as unknown as WorkflowFile;

type Updater = (wf: WorkflowFile) => WorkflowFile;

const show = (request?: { nodeId: string; seq: number }) => {
  const onUpdateNode = vi.fn();
  const onUpdateWorkflow = vi.fn<(updater: Updater, kind?: string) => void>();
  const container = render(
    <ToastProvider>
      <PropertiesInspector selectedNode={agent} onUpdateNode={onUpdateNode} onUpdateWorkflow={onUpdateWorkflow}
        workflow={workflow} nodeCount={2} openEditorRequest={request} />
    </ToastProvider>,
  );
  return { container, onUpdateNode, onUpdateWorkflow };
};

const dialog = () => document.querySelector<HTMLElement>('[role="dialog"][aria-label="Edit agent Draft"]');
const button = (root: Element, text: string) =>
  [...root.querySelectorAll('button')].find((candidate) => candidate.textContent?.trim() === text)!;
const key = (init: KeyboardEventInit) => act(() => { window.dispatchEvent(new KeyboardEvent('keydown', { bubbles: true, ...init })); });

afterEach(() => { document.body.innerHTML = ''; });

describe('agent editor dialog', () => {
  it('opens from the panel and keeps changes in a draft until Apply, as one undo step', () => {
    const { container, onUpdateNode, onUpdateWorkflow } = show();
    click(button(container, 'Edit agent'));
    const open = dialog()!;
    expect(open).not.toBeNull();
    expect(open.textContent).toContain('Fallback models');

    type(byLabel<HTMLSelectElement>(open, 'Evidence payloads'), 'none');
    expect(onUpdateNode).not.toHaveBeenCalled();
    expect(onUpdateWorkflow).not.toHaveBeenCalled();

    click(button(open, 'Apply'));
    expect(onUpdateWorkflow).toHaveBeenCalledTimes(1);
    const [updater, kind] = onUpdateWorkflow.mock.calls[0];
    expect(kind).toMatch(/^agent-dialog:draft:/);
    const applied = updater(workflow);
    expect(applied.nodes[0].agentConfig?.evidence).toEqual({ payloads: 'none' });
    expect(applied.nodes[1]).toBe(task);
    expect(applied.edges.filter((edge) => edge.source === 'draft').map((edge) => edge.target)).toEqual(['sync']);
  });

  it('builds the output schema from properties', () => {
    const { container, onUpdateWorkflow } = show();
    click(container.querySelector('[aria-label="Edit Output contract"]')!);
    const open = dialog()!;
    click(button(open, 'Add the first property'));
    type(byLabel<HTMLInputElement>(open, 'Property name 1'), 'decision');
    type(byLabel<HTMLSelectElement>(open, 'Property type decision'), 'enum');
    type(byLabel<HTMLInputElement>(open, 'Allowed values decision'), 'approve, reject');
    click(byLabel(open, 'Required decision'));
    click(button(open, 'Apply'));
    const applied = onUpdateWorkflow.mock.calls[0][0](workflow);
    expect(applied.nodes[0].agentConfig?.outputSchema).toEqual({
      type: 'object',
      properties: { decision: { type: 'string', enum: ['approve', 'reject'] } },
      required: ['decision'],
    });
  });

  it('asks before discarding changes on Escape', () => {
    const { container, onUpdateWorkflow } = show();
    click(button(container, 'Edit agent'));
    type(byLabel<HTMLSelectElement>(dialog()!, 'Evidence payloads'), 'none');
    key({ key: 'Escape' });
    expect(dialog()?.textContent).toContain('Close again to discard them');
    key({ key: 'Escape' });
    expect(onUpdateWorkflow).not.toHaveBeenCalled();
  });

  it('applies with Ctrl+Enter, and opens on a request from the canvas', () => {
    const { onUpdateWorkflow } = show({ nodeId: 'draft', seq: 1 });
    const open = dialog()!;
    expect(open).not.toBeNull();
    expect(open.textContent).toContain('${lead}');
    type(byLabel<HTMLSelectElement>(open, 'Evidence payloads'), 'redacted');
    key({ key: 'Enter', ctrlKey: true });
    expect(onUpdateWorkflow).toHaveBeenCalledTimes(1);
  });
});
