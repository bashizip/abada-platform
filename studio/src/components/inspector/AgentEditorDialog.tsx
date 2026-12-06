import React, { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import { createPortal } from 'react-dom';
import { AnimatePresence } from 'motion/react';
import { X } from 'lucide-react';
import { MotionBackdrop, MotionPanel, TooltipProvider } from '@/components/ui';
import { NodeGlyph } from '@/features/designer/nodes/shapes';
import { useAplValidation } from '@/hooks/useAplValidation';
import type { WorkflowFile } from '@/types';
import { AgentEditorBody } from './AgentEditor';
import { AGENT_SECTIONS, sectionIssues, type AgentSectionId } from './agentSections';
import { IssueCount } from './InspectorKit';
import { ActiveSection, SectionScope } from './sectionScope';
import { editorPropsFor, mergeNodeFromDraft } from './editorProps';

interface AgentEditorDialogProps {
  /** The agent node being edited; nothing is shown when null. */
  nodeId: string | null;
  /** The section to bring into view when the dialog opens. */
  section?: string;
  workflow?: WorkflowFile;
  projectId?: string;
  onClose: () => void;
  /** Writes the edited node (and the edges leaving it) back, as one undo step. */
  onApply: (updater: (wf: WorkflowFile) => WorkflowFile) => void;
}

const sameJson = (a: unknown, b: unknown) => JSON.stringify(a) === JSON.stringify(b);

const isSection = (id: string | undefined): id is AgentSectionId =>
  AGENT_SECTIONS.some((item) => item.id === id);

/**
 * The agent editor with room to work: one tab per section of the agent, each
 * tab with the engine's issues for its section, and changes kept in a draft
 * until Apply writes them back as one undo step. The engine validates the
 * draft as it changes, so issues appear before anything is applied.
 */
export const AgentEditorDialog: React.FC<AgentEditorDialogProps> = ({
  nodeId, section, workflow, projectId, onClose, onApply,
}) => {
  const [draft, setDraft] = useState<WorkflowFile | null>(null);
  const [confirmDiscard, setConfirmDiscard] = useState(false);
  const [tab, setTab] = useState<AgentSectionId>('model');
  const body = useRef<HTMLDivElement>(null);
  const open = nodeId !== null && workflow !== undefined;

  // A new draft each time the dialog opens; edits on the canvas behind it are not expected while it is open.
  useEffect(() => {
    setDraft(open ? workflow! : null);
    setConfirmDiscard(false);
    if (open) setTab(isSection(section) ? section : 'model');
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [open, nodeId]);

  const validation = useAplValidation(draft, open && draft !== null);
  const original = workflow?.nodes.find((node) => node.id === nodeId);
  const node = draft?.nodes.find((candidate) => candidate.id === nodeId);
  const issues = useMemo(() => (nodeId ? validation.issuesByNode.get(nodeId) ?? [] : []), [validation, nodeId]);
  const dirty = !!draft && !!node && (!sameJson(node, original)
    || !sameJson(draft.edges.filter((edge) => edge.source === nodeId), workflow?.edges.filter((edge) => edge.source === nodeId)));

  const choose = (id: AgentSectionId) => {
    setTab(id);
    if (body.current) body.current.scrollTop = 0;
  };

  const apply = useCallback(() => {
    if (draft && nodeId && dirty) onApply((wf) => mergeNodeFromDraft(wf, draft, nodeId));
    onClose();
  }, [draft, nodeId, dirty, onApply, onClose]);

  const requestClose = useCallback(() => {
    if (dirty && !confirmDiscard) setConfirmDiscard(true);
    else onClose();
  }, [dirty, confirmDiscard, onClose]);

  // Captured at the window so a dialog underneath (the AI workspace) does not also close.
  useEffect(() => {
    if (!open) return undefined;
    const onKey = (event: KeyboardEvent) => {
      if (event.key === 'Escape') {
        event.stopImmediatePropagation();
        requestClose();
      } else if (event.key === 'Enter' && (event.metaKey || event.ctrlKey)) {
        event.preventDefault();
        event.stopImmediatePropagation();
        apply();
      }
    };
    window.addEventListener('keydown', onKey, true);
    return () => window.removeEventListener('keydown', onKey, true);
  }, [open, requestClose, apply]);

  const props = draft && node ? editorPropsFor({
    node,
    workflow: draft,
    projectId,
    issues,
    update: (updated) => setDraft((wf) => wf && { ...wf, nodes: wf.nodes.map((n) => (n.id === updated.id ? updated : n)) }),
    updateWorkflow: (updater) => setDraft((wf) => wf && updater(wf)),
  }) : null;

  return createPortal(
    <AnimatePresence>
      {open && props && node && (
        <MotionBackdrop key="agent-dialog" initial="initial" animate="enter" exit="exit"
          className="fixed inset-0 z-[var(--elevation-modal)] flex items-center justify-center bg-black/70 p-4 backdrop-blur-sm sm:p-6"
          onClick={requestClose}>
          <MotionPanel role="dialog" aria-modal="true" aria-label={`Edit agent ${node.title || node.id}`}
            initial="initial" animate="enter" exit="exit" onClick={(event) => event.stopPropagation()}
            className="flex h-[90vh] w-full max-w-6xl flex-col overflow-hidden rounded-2xl border border-hairline bg-mocha shadow-warm-xl">
            <TooltipProvider delayDuration={0}>
              <header className="flex items-center gap-3 border-b border-hairline px-5 py-3">
                <NodeGlyph kind="agent" size={24} />
                <div className="min-w-0 flex-1">
                  <h2 className="truncate text-sm font-semibold text-linen">{node.title || node.id}</h2>
                  <p className="truncate text-[11px] text-sand">
                    Agent · <code className="font-mono">{node.id}</code> · changes stay in this dialog until you apply them
                  </p>
                </div>
                <button type="button" onClick={requestClose} aria-label="Close"
                  className="flex h-7 w-7 shrink-0 items-center justify-center rounded-lg border border-hairline text-sand hover:bg-mocha-hover hover:text-linen">
                  <X className="h-3.5 w-3.5" />
                </button>
              </header>

              <div className="flex min-h-0 flex-1 flex-col md:flex-row">
                <nav
                  className="shrink-0 overflow-x-auto border-b border-hairline bg-mocha-deep p-2 md:w-56 md:overflow-y-auto md:border-b-0 md:border-r md:p-3">
                  <div role="tablist" aria-orientation="vertical" aria-label="Agent sections" className="flex gap-0.5 md:flex-col"
                    onKeyDown={(event) => {
                      const step = { ArrowDown: 1, ArrowRight: 1, ArrowUp: -1, ArrowLeft: -1 }[event.key];
                      if (!step) return;
                      event.preventDefault();
                      const at = AGENT_SECTIONS.findIndex((item) => item.id === tab);
                      const next = AGENT_SECTIONS[(at + step + AGENT_SECTIONS.length) % AGENT_SECTIONS.length].id;
                      choose(next);
                      event.currentTarget.querySelector<HTMLButtonElement>(`[data-tab="${next}"]`)?.focus();
                    }}>
                    {AGENT_SECTIONS.map((item) => (
                      <button key={item.id} type="button" role="tab" data-tab={item.id} id={`agent-tab-${item.id}`}
                        aria-selected={tab === item.id} aria-controls="agent-tab-panel" tabIndex={tab === item.id ? 0 : -1}
                        onClick={() => choose(item.id)}
                        className={`flex shrink-0 items-center gap-2 whitespace-nowrap rounded-lg px-2.5 py-1.5 text-left text-xs md:w-full ${tab === item.id
                          ? 'bg-mocha-hover font-medium text-linen' : 'text-linen-muted hover:bg-mocha-hover hover:text-linen'}`}>
                        <span className="min-w-0 flex-1 truncate">{item.title}</span>
                        <IssueCount issues={sectionIssues(issues, item.id)} />
                      </button>
                    ))}
                  </div>
                </nav>
                <div ref={body} id="agent-tab-panel" role="tabpanel" aria-labelledby={`agent-tab-${tab}`}
                  className="min-h-0 flex-1 overflow-y-auto px-6 py-5">
                  <SectionScope.Provider value="agent-dialog">
                    <ActiveSection.Provider value={tab}>
                      <div className="mx-auto max-w-3xl space-y-3">
                        <AgentEditorBody {...props} />
                      </div>
                    </ActiveSection.Provider>
                  </SectionScope.Provider>
                </div>
              </div>

              <footer className="flex items-center gap-2 border-t border-hairline px-5 py-3">
                {confirmDiscard ? (
                  <p role="alert" className="flex-1 text-[11px] text-saffron">
                    You have changes that are not applied. Close again to discard them.
                  </p>
                ) : (
                  <p className="flex-1 text-[11px] text-sand">
                    {issues.length ? `${issues.length} validation issue${issues.length === 1 ? '' : 's'}` : 'No validation issues'}
                    <span className="hidden sm:inline"> · Esc closes · Ctrl/⌘ + Enter applies</span>
                  </p>
                )}
                <button type="button" onClick={confirmDiscard ? onClose : requestClose}
                  className="rounded-lg border border-hairline px-3 py-1.5 text-xs text-sand hover:bg-mocha-hover hover:text-linen">
                  {confirmDiscard ? 'Discard changes' : 'Close'}
                </button>
                <button type="button" onClick={apply} disabled={!dirty}
                  className="rounded-lg bg-saffron px-3 py-1.5 text-xs font-semibold text-charcoal hover:bg-saffron-bright disabled:opacity-40">
                  Apply
                </button>
              </footer>
            </TooltipProvider>
          </MotionPanel>
        </MotionBackdrop>
      )}
    </AnimatePresence>,
    document.body,
  );
};
