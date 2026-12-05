import type { AplValidationIssue } from '@/api/apl';
import { isOutcomeRouteEdge, setRoute, syncRouteEdges, type Route } from '@/lib/apl/routes';
import type { WorkflowFile, WorkflowNode } from '@/types';
import type { NodeEditorProps } from './nodeEditor';

/**
 * The props every node editor receives, wired to one workflow: the properties
 * panel wires them to the process on the canvas, the agent dialog to its draft.
 */
export function editorPropsFor(args: {
  node: WorkflowNode;
  workflow?: WorkflowFile;
  projectId?: string;
  issues: AplValidationIssue[];
  update: (node: WorkflowNode) => void;
  updateWorkflow?: (updater: (wf: WorkflowFile) => WorkflowFile) => void;
}): NodeEditorProps {
  const { node, workflow, projectId, issues, update, updateWorkflow } = args;
  return {
    node,
    nodes: workflow?.nodes ?? [],
    workflow,
    projectId,
    issues,
    update,
    updateWorkflow,
    routeTo: (route: Route, target: string | null) =>
      updateWorkflow?.((wf) => setRoute(wf, node.id, route, target)),
    commitWithRoutes: (updated, dropNext = false) => updateWorkflow?.((wf) => syncRouteEdges({
      ...wf,
      nodes: wf.nodes.map((candidate) => (candidate.id === updated.id ? updated : candidate)),
      // A review with outcomes, or an agent with routes, has no `next`: its exits are the outcomes or routes.
      edges: dropNext ? wf.edges.filter((edge) => edge.source !== updated.id || isOutcomeRouteEdge(edge)) : wf.edges,
    })),
    nextTarget: workflow?.edges.find((edge) => edge.source === node.id && !isOutcomeRouteEdge(edge))?.target,
  };
}

/**
 * Carries one node's edited state from a draft back into the workflow: the
 * node itself and every edge leaving it (its next step and its routes).
 */
export function mergeNodeFromDraft(workflow: WorkflowFile, draft: WorkflowFile, nodeId: string): WorkflowFile {
  const edited = draft.nodes.find((node) => node.id === nodeId);
  if (!edited) return workflow;
  return syncRouteEdges({
    ...workflow,
    nodes: workflow.nodes.map((node) => (node.id === nodeId ? edited : node)),
    edges: [
      ...workflow.edges.filter((edge) => edge.source !== nodeId),
      ...draft.edges.filter((edge) => edge.source === nodeId),
    ],
  });
}
