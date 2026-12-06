import React, { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import { createPortal } from 'react-dom';
import {
  Archive, ChevronRight, Database, FileJson, FileText, FileUp, Folder,
  FolderInput, FolderPlus, FolderTree, Download, Loader2, Lock, Pencil, Plus,
  RefreshCw, Trash2, Wrench, X, Check,
} from 'lucide-react';
import {
  ProjectAPI, ProjectResourceContent, ProjectTreeNode,
  ResourceKind, flattenTreeFolders,
} from '@/api/projects';
import { WorkflowFile } from '@/types';
import { FormEditor } from '@/features/designer/FormEditor';
import { FormSchema } from '@/features/inbox/formSchema';
import { emptyFormSchema, formResourceOf } from '@/lib/forms/formResource';
import { JsonViewer } from '@/components/json/JsonViewer';

/** The parsed JSON, or undefined when the text is not JSON (it is then shown as text). */
const parseJson = (text: string): unknown => {
  try { return JSON.parse(text); } catch { return undefined; }
};

interface ProjectExplorerProps {
  projectId: string;
  activeWorkflowId?: string;
  workflows: WorkflowFile[];
  onSelectWorkflow: (id: string) => void;
  onActivateWorkflow: (workflow: WorkflowFile) => void;
  onRemoveDocument: (documentId: string) => void;
  onNewWorkflow: () => void;
  refreshKey?: number;
}

type RowKind = 'folder' | 'document' | 'resource';

/** The six system roots define what a folder may contain. */
type FolderDomain = 'processes' | 'forms' | 'other';

const topRootOf = (path: string): string => path.split('/')[0] || path;

const domainOf = (path: string): FolderDomain => {
  const root = topRootOf(path);
  if (root === 'processes') return 'processes';
  if (root === 'forms') return 'forms';
  return 'other';
};

interface MoveTarget {
  kind: RowKind;
  id: string;
  revision: number;
  display: string;
  resourceKind?: ResourceKind;
}

interface NewResourceState {
  folderId: string | null;
  name: string;
  kind: ResourceKind;
  contentType: string;
  contentBase64: string;
}

const base64ToBytes = (base64: string): Uint8Array<ArrayBuffer> => {
  const binary = atob(base64);
  const bytes = new Uint8Array(binary.length);
  for (let index = 0; index < binary.length; index++) bytes[index] = binary.charCodeAt(index);
  return bytes;
};

const base64ToText = (base64: string): string =>
  new TextDecoder('utf-8').decode(base64ToBytes(base64));

/** forms/ only accepts FORM JSON files; other roots take generic resources. */
const contentTypeFor = (resource: NewResourceState, domain: FolderDomain): string => {
  if (domain === 'forms') return 'application/json';
  return resource.contentType || 'application/octet-stream';
};

const readFileAsBase64 = (file: File): Promise<string> => new Promise((resolve, reject) => {
  const reader = new FileReader();
  reader.onload = () => {
    const result = String(reader.result || '');
    resolve(result.slice(result.indexOf(',') + 1));
  };
  reader.onerror = () => reject(reader.error);
  reader.readAsDataURL(file);
});

export const ProjectExplorer: React.FC<ProjectExplorerProps> = ({
  projectId,
  activeWorkflowId,
  workflows,
  onSelectWorkflow,
  onActivateWorkflow,
  onRemoveDocument,
  onNewWorkflow,
  refreshKey = 0,
}) => {
  const [tree, setTree] = useState<ProjectTreeNode[] | null>(null);
  const [loadError, setLoadError] = useState<string | null>(null);
  const [actionError, setActionError] = useState<string | null>(null);
  const [expanded, setExpanded] = useState<Set<string>>(new Set());
  const [renaming, setRenaming] = useState<{ kind: RowKind; id: string } | null>(null);
  const [renameValue, setRenameValue] = useState('');
  const [creatingFolderIn, setCreatingFolderIn] = useState<string | null>(null);
  const [newFolderValue, setNewFolderValue] = useState('');
  const [newResource, setNewResource] = useState<NewResourceState | null>(null);
  const [moving, setMoving] = useState<MoveTarget | null>(null);
  const [preview, setPreview] = useState<ProjectResourceContent | null>(null);
  /** Folder a blank form is being designed for; the file is created on first save. */
  const [newFormIn, setNewFormIn] = useState<{ folderId: string; path: string } | null>(null);
  const [busy, setBusy] = useState(false);
  const initializedProject = useRef<string | null>(null);

  const refetch = useCallback(async (): Promise<void> => {
    try {
      setTree(await ProjectAPI.tree(projectId));
      setLoadError(null);
    } catch (reason) {
      setLoadError(reason instanceof Error ? reason.message : String(reason));
    }
  }, [projectId]);

  useEffect(() => {
    void refetch();
  }, [projectId, refreshKey, refetch]);

  useEffect(() => {
    if (initializedProject.current === projectId || tree === null) return;
    initializedProject.current = projectId;
    const processes = tree.find((node) => node.kind === 'FOLDER' && node.name === 'processes');
    setExpanded(new Set(processes ? [processes.id] : []));
  }, [projectId, tree]);

  const folderEntries = useMemo(() => flattenTreeFolders(tree ?? []), [tree]);

  const run = async (operation: () => Promise<void>, failMessage: string): Promise<void> => {
    if (busy) return;
    setBusy(true);
    setActionError(null);
    try {
      await operation();
    } catch (reason) {
      setActionError(`${failMessage}: ${reason instanceof Error ? reason.message : String(reason)}`);
    } finally {
      setBusy(false);
    }
  };

  const toggleFolder = (folderId: string): void => {
    setExpanded((current) => {
      const next = new Set(current);
      if (next.has(folderId)) next.delete(folderId);
      else next.add(folderId);
      return next;
    });
  };

  const openDocument = (node: ProjectTreeNode): void => {
    const known = workflows.find((workflow) => workflow.documentId === node.id);
    if (known) {
      onSelectWorkflow(known.id);
      return;
    }
    void ProjectAPI.documents(projectId).then((documents) => {
      const document = documents.find((item) => item.id === node.id);
      if (document) onActivateWorkflow(ProjectAPI.workflow(document));
    }).catch(() => setActionError('Could not load the process document'));
  };

  const startRename = (kind: RowKind, id: string, currentName: string): void => {
    setRenaming({ kind, id });
    setRenameValue(currentName);
  };

  const commitRename = (kind: RowKind, id: string, revision: number): void => {
    const name = renameValue.trim();
    if (!name || !renaming) return;
    const operation = kind === 'folder'
      ? () => ProjectAPI.renameFolder(projectId, id, name).then(() => undefined)
      : kind === 'document'
        ? () => ProjectAPI.renameDocument(projectId, id, name, revision).then(() => undefined)
        : () => ProjectAPI.renameResource(projectId, id, name, revision).then(() => undefined);
    void run(async () => {
      await operation();
      setRenaming(null);
      await refetch();
    }, 'Rename failed');
  };

  const createFolder = (parentId: string): void => {
    const name = newFolderValue.trim();
    if (!name) return;
    void run(async () => {
      const created = await ProjectAPI.createFolder(projectId, name, parentId);
      setCreatingFolderIn(null);
      setNewFolderValue('');
      await refetch();
      setExpanded((current) => new Set(current).add(created.id).add(parentId));
    }, 'Folder creation failed');
  };

  const openPreview = async (node: ProjectTreeNode): Promise<void> => {
    setActionError(null);
    try {
      setPreview(await ProjectAPI.getResource(projectId, node.id));
    } catch (reason) {
      setActionError(`Could not open file: ${reason instanceof Error ? reason.message : String(reason)}`);
    }
  };

  const downloadPreview = (resource: ProjectResourceContent): void => {
    const blob = new Blob([base64ToBytes(resource.contentBase64)],
      { type: resource.contentType || 'application/octet-stream' });
    const url = URL.createObjectURL(blob);
    const anchor = document.createElement('a');
    anchor.href = url;
    anchor.download = resource.name;
    anchor.click();
    URL.revokeObjectURL(url);
  };

  const replacePreview = async (resource: ProjectResourceContent, file: File): Promise<void> => {
    const base64 = await readFileAsBase64(file);
    await run(async () => {
      const updated = await ProjectAPI.replaceResource(projectId, resource.id,
        file.type || resource.contentType, base64, resource.revision);
      setPreview(await ProjectAPI.getResource(projectId, updated.id));
      await refetch();
    }, 'Replace failed');
  };

  const submitNewResource = (): void => {
    if (!newResource) return;
    const targetPath = newResource.folderId
      ? folderEntries.find((entry) => entry.folder.id === newResource.folderId)?.path
      : undefined;
    const domain = targetPath ? domainOf(targetPath) : 'other';
    const name = domain === 'forms' && !newResource.name.trim().endsWith('.json')
      ? `${newResource.name.trim()}.json`
      : newResource.name;
    const kind = domain === 'forms' ? 'FORM' : newResource.kind;
    if (!name.trim() || !newResource.contentBase64) {
      setActionError('Provide a file name and select a file to import');
      return;
    }
    void run(async () => {
      await ProjectAPI.createResource(projectId, name.trim(), kind,
        contentTypeFor(newResource, domain), newResource.contentBase64, newResource.folderId);
      setNewResource(null);
      await refetch();
    }, 'File creation failed');
  };

  const createForm = (folderId: string, schema: FormSchema): void => {
    const { name, contentBase64 } = formResourceOf(schema);
    void run(async () => {
      await ProjectAPI.createResource(projectId, name, 'FORM', 'application/json', contentBase64, folderId);
      setNewFormIn(null);
      await refetch();
      setExpanded((current) => new Set(current).add(folderId));
    }, 'Form creation failed');
  };

  const openImport = (node: ProjectTreeNode): void => {
    const forms = domainOf(node.path) === 'forms';
    setNewResource({
      folderId: node.id, name: '', kind: forms ? 'FORM' : 'RESOURCE',
      contentType: forms ? 'application/json' : 'application/octet-stream',
      contentBase64: '' });
  };

  const deleteFolder = (node: ProjectTreeNode): void => {
    const affected: string[] = [];
    const collect = (current: ProjectTreeNode): void => {
      if (current.kind === 'DOCUMENT') affected.push(current.id);
      current.children.forEach(collect);
    };
    collect(node);
    if (!window.confirm(
      `Delete folder "${node.path}"?\n\nAll process files inside are archived (deployments stay live) and every other file is permanently removed.`
    )) return;
    void run(async () => {
      await ProjectAPI.deleteFolder(projectId, node.id);
      affected.forEach(onRemoveDocument);
      await refetch();
    }, 'Folder deletion failed');
  };

  const archiveDocument = (node: ProjectTreeNode): void => {
    if (!window.confirm(`Archive "${node.path}"? The process stays deployed, but the file is hidden and read-only.`)) return;
    void run(async () => {
      await ProjectAPI.archiveDocument(projectId, node.id, true, node.revision);
      onRemoveDocument(node.id);
      await refetch();
    }, 'Archive failed');
  };

  const excludedMoveTargets = (): Set<string> => {
    if (!moving || moving.kind !== 'folder') return new Set();
    const excluded = new Set<string>();
    const findNode = (nodes: ProjectTreeNode[], id: string): ProjectTreeNode | null => {
      for (const node of nodes) {
        if (node.id === id) return node;
        const found = findNode(node.children, id);
        if (found) return found;
      }
      return null;
    };
    const collect = (node: ProjectTreeNode): void => {
      node.children.forEach((child) => {
        if (child.kind !== 'FOLDER') return;
        excluded.add(child.id);
        collect(child);
      });
    };
    const target = findNode(tree ?? [], moving.id);
    if (target) {
      excluded.add(target.id);
      collect(target);
    }
    return excluded;
  };

  const excluded = excludedMoveTargets();

  // Domain-aware move targets: APL documents stay under processes/, JSON form
  // files under forms/, everything else under the other four system roots,
  // and user folders never leave their system root.
  const moveTargets = folderEntries.filter((entry) => {
    if (!moving) return false;
    if (moving.kind === 'folder') return topRootOf(entry.path) === topRootOf(moving.display);
    if (moving.kind === 'document') return domainOf(entry.path) === 'processes';
    return moving.resourceKind === 'FORM'
      ? domainOf(entry.path) === 'forms'
      : domainOf(entry.path) === 'other';
  });

  const commitMove = (folderId: string | null): void => {
    if (!moving) return;
    const operation = moving.kind === 'folder'
      ? () => ProjectAPI.moveFolder(projectId, moving.id, folderId, moving.revision).then(() => undefined)
      : moving.kind === 'document'
        ? () => ProjectAPI.moveDocument(projectId, moving.id, folderId, moving.revision).then(() => undefined)
        : () => ProjectAPI.moveResource(projectId, moving.id, folderId, moving.revision).then(() => undefined);
    void run(async () => {
      await operation();
      setMoving(null);
      await refetch();
    }, 'Move failed');
    setMoving(null);
  };

  const isActiveDocument = (node: ProjectTreeNode): boolean =>
    !!workflows.find((workflow) => workflow.documentId === node.id && workflow.id === activeWorkflowId);

  const drafts = workflows.filter((workflow) => !workflow.documentId);

  const renderFolderRow = (node: ProjectTreeNode, depth: number): React.ReactElement => {
    const isSystemRoot = node.system === true;
    return (
      <div key={node.id} className="group">
        <div
          className={`flex items-center gap-1.5 px-2 py-1.5 rounded-lg hover:bg-mocha-hover cursor-pointer ${
            isSystemRoot ? 'bg-charcoal/50 border border-hairline/60 text-linen' : 'text-linen'}`}
          style={{ paddingLeft: 8 + depth * 14 }}
          onClick={() => toggleFolder(node.id)}
        >
          <ChevronRight className={`w-3.5 h-3.5 text-sand shrink-0 transition-transform duration-200 ease-out ${expanded.has(node.id) ? 'rotate-90' : ''}`} />
          <Folder className={`w-4 h-4 shrink-0 ${expanded.has(node.id) ? 'text-saffron' : 'text-sand'}`} />
          <span className="text-xs font-medium truncate flex-1">{node.name}</span>
          {isSystemRoot && (
            <span title="System folder — locked, cannot be renamed, moved or deleted">
              <Lock className="w-3 h-3 text-desert-rose/70 shrink-0" />
            </span>
          )}
          <span className="hidden group-hover:flex items-center gap-0.5 shrink-0">
            {domainOf(node.path) === 'processes' ? (
              <button title="New process" disabled={busy}
                onClick={(event) => { event.stopPropagation(); onNewWorkflow(); }}
                className="p-1 rounded hover:bg-charcoal text-sand hover:text-saffron">
                <Plus className="w-3 h-3" />
              </button>
            ) : domainOf(node.path) === 'forms' ? (
              <>
                <button title="New form" aria-label="New form" disabled={busy}
                  onClick={(event) => { event.stopPropagation(); setNewFormIn({ folderId: node.id, path: node.path }); }}
                  className="p-1 rounded hover:bg-charcoal text-sand hover:text-mineral-teal">
                  <Plus className="w-3 h-3" />
                </button>
                <button title="Import form JSON" aria-label="Import form JSON" disabled={busy}
                  onClick={(event) => { event.stopPropagation(); openImport(node); }}
                  className="p-1 rounded hover:bg-charcoal text-sand hover:text-mineral-teal">
                  <FileUp className="w-3 h-3" />
                </button>
              </>
            ) : (
              <button title="New file" disabled={busy}
                onClick={(event) => { event.stopPropagation(); openImport(node); }}
                className="p-1 rounded hover:bg-charcoal text-sand hover:text-mineral-teal">
                <Plus className="w-3 h-3" />
              </button>
            )}
            <button title="New subfolder" disabled={busy}
              onClick={(event) => { event.stopPropagation(); setCreatingFolderIn(node.id); setNewFolderValue(''); }}
              className="p-1 rounded hover:bg-charcoal text-sand hover:text-saffron">
              <FolderPlus className="w-3 h-3" />
            </button>
            {!isSystemRoot && (
              <>
                <button title="Rename" disabled={busy}
                  onClick={(event) => { event.stopPropagation(); startRename('folder', node.id, node.name); }}
                  className="p-1 rounded hover:bg-charcoal text-sand hover:text-linen">
                  <Pencil className="w-3 h-3" />
                </button>
                <button title="Move" disabled={busy}
                  onClick={(event) => { event.stopPropagation(); setMoving({ kind: 'folder', id: node.id, revision: node.revision, display: node.path }); }}
                  className="p-1 rounded hover:bg-charcoal text-sand hover:text-linen">
                  <FolderInput className="w-3 h-3" />
                </button>
                <button title="Delete folder" disabled={busy}
                  onClick={(event) => { event.stopPropagation(); deleteFolder(node); }}
                  className="p-1 rounded hover:bg-charcoal text-sand hover:text-desert-rose">
                  <Trash2 className="w-3 h-3" />
                </button>
              </>
            )}
          </span>
        </div>
      {renaming && renaming.kind === 'folder' && renaming.id === node.id && (
        <form className="flex items-center gap-1 px-2 ml-6" style={{ paddingLeft: 20 + depth * 14 }}
          onSubmit={(event) => { event.preventDefault(); commitRename('folder', node.id, node.revision); }}>
          <input autoFocus value={renameValue}
            onChange={(event) => setRenameValue(event.target.value)}
            onKeyDown={(event) => { if (event.key === 'Escape') setRenaming(null); }}
            className="flex-1 min-w-0 bg-charcoal border border-hairline rounded px-2 py-1 text-xs text-linen" />
          <button type="submit" className="p-1 text-sage-green"><Check className="w-3.5 h-3.5" /></button>
          <button type="button" onClick={() => setRenaming(null)} className="p-1 text-sand"><X className="w-3.5 h-3.5" /></button>
        </form>
      )}
      <div
        className={`grid transition-[grid-template-rows] duration-300 ease-out ${expanded.has(node.id) ? 'opacity-100' : 'opacity-0'}`}
        style={{ gridTemplateRows: expanded.has(node.id) ? '1fr' : '0fr' }}
      >
        <div className="overflow-hidden min-h-0 transition-opacity duration-200 ease-out">
          {creatingFolderIn === node.id && (
            <form className="flex items-center gap-1 px-2 py-1" style={{ paddingLeft: 20 + depth * 14 }}
              onSubmit={(event) => { event.preventDefault(); createFolder(node.id); }}>
              <Folder className="w-3.5 h-3.5 text-sand shrink-0" />
              <input autoFocus value={newFolderValue} placeholder="Folder name"
                onChange={(event) => setNewFolderValue(event.target.value)}
                onKeyDown={(event) => { if (event.key === 'Escape') { setCreatingFolderIn(null); setNewFolderValue(''); } }}
                className="flex-1 min-w-0 bg-charcoal border border-hairline rounded px-2 py-1 text-xs text-linen" />
              <button type="submit" className="p-1 text-sage-green"><Check className="w-3.5 h-3.5" /></button>
              <button type="button" onClick={() => { setCreatingFolderIn(null); setNewFolderValue(''); }} className="p-1 text-sand"><X className="w-3.5 h-3.5" /></button>
            </form>
          )}
          {node.children.map((child) => renderRow(child, depth + 1))}
        </div>
      </div>
    </div>
  );
  };

  const renderDocumentRow = (node: ProjectTreeNode, depth: number): React.ReactElement => {
    const active = isActiveDocument(node);
    return (
      <div key={node.id} className="group">
        <div
          className={`flex items-center gap-1.5 px-2 py-1.5 rounded-lg cursor-pointer text-linen ${
            active ? 'bg-charcoal border border-saffron/40' : 'hover:bg-mocha-hover border border-transparent'}`}
          style={{ paddingLeft: 8 + depth * 14 }}
          onClick={() => openDocument(node)}
        >
          <FileText className={`w-4 h-4 shrink-0 ${active ? 'text-saffron' : 'text-sand'}`} />
          <span className="text-xs truncate flex-1">{node.name}</span>
          <span className="hidden group-hover:flex items-center gap-0.5 shrink-0">
            <button title="Rename" disabled={busy}
              onClick={(event) => { event.stopPropagation(); startRename('document', node.id, node.name); }}
              className="p-1 rounded hover:bg-charcoal text-sand hover:text-linen">
              <Pencil className="w-3 h-3" />
            </button>
            <button title="Move to folder" disabled={busy}
              onClick={(event) => { event.stopPropagation(); setMoving({ kind: 'document', id: node.id, revision: node.revision, display: node.path }); }}
              className="p-1 rounded hover:bg-charcoal text-sand hover:text-linen">
              <FolderInput className="w-3 h-3" />
            </button>
            <button title="Archive" disabled={busy}
              onClick={(event) => { event.stopPropagation(); archiveDocument(node); }}
              className="p-1 rounded hover:bg-charcoal text-sand hover:text-desert-rose">
              <Archive className="w-3 h-3" />
            </button>
          </span>
        </div>
        {renaming && renaming.kind === 'document' && renaming.id === node.id && (
          <form className="flex items-center gap-1 px-2" style={{ paddingLeft: 20 + depth * 14 }}
            onSubmit={(event) => { event.preventDefault(); commitRename('document', node.id, node.revision); }}>
            <input autoFocus value={renameValue}
              onChange={(event) => setRenameValue(event.target.value)}
              onKeyDown={(event) => { if (event.key === 'Escape') setRenaming(null); }}
              className="flex-1 min-w-0 bg-charcoal border border-hairline rounded px-2 py-1 text-xs text-linen" />
            <button type="submit" className="p-1 text-sage-green"><Check className="w-3.5 h-3.5" /></button>
            <button type="button" onClick={() => setRenaming(null)} className="p-1 text-sand"><X className="w-3.5 h-3.5" /></button>
          </form>
        )}
      </div>
    );
  };

  const renderResourceRow = (node: ProjectTreeNode, depth: number): React.ReactElement => {
    const kind: ResourceKind = node.status === 'FORM' || node.status === 'TOOL_SERVER' || node.status === 'ENTITY_TYPE'
      ? node.status : 'RESOURCE';
    const Icon = kind === 'FORM' ? FileJson : kind === 'TOOL_SERVER' ? Wrench : kind === 'ENTITY_TYPE' ? Database : FileText;
    return (
      <div key={node.id} className="group">
        <div
          className="flex items-center gap-1.5 px-2 py-1.5 rounded-lg cursor-pointer hover:bg-mocha-hover text-linen border border-transparent"
          style={{ paddingLeft: 8 + depth * 14 }}
          onClick={() => void openPreview(node)}
        >
          <Icon className={`w-4 h-4 shrink-0 ${kind === 'FORM' ? 'text-mineral-teal' : kind === 'TOOL_SERVER' ? 'text-saffron' : kind === 'ENTITY_TYPE' ? 'text-mineral-teal' : 'text-amethyst'}`} />
          <span className="text-xs truncate flex-1">{node.name}</span>
          <span className="hidden group-hover:flex items-center gap-0.5 shrink-0">
            <button title="Rename" disabled={busy}
              onClick={(event) => { event.stopPropagation(); startRename('resource', node.id, node.name); }}
              className="p-1 rounded hover:bg-charcoal text-sand hover:text-linen">
              <Pencil className="w-3 h-3" />
            </button>
            <button title="Move to folder" disabled={busy}
              onClick={(event) => { event.stopPropagation(); setMoving({ kind: 'resource', id: node.id, revision: node.revision, display: node.path, resourceKind: kind }); }}
              className="p-1 rounded hover:bg-charcoal text-sand hover:text-linen">
              <FolderInput className="w-3 h-3" />
            </button>
            <button title="Delete" disabled={busy}
              onClick={(event) => {
                event.stopPropagation();
                if (!window.confirm(`Delete "${node.path}" permanently?`)) return;
                void run(async () => {
                  await ProjectAPI.deleteResource(projectId, node.id);
                  await refetch();
                }, 'File deletion failed');
              }}
              className="p-1 rounded hover:bg-charcoal text-sand hover:text-desert-rose">
              <Trash2 className="w-3 h-3" />
            </button>
          </span>
        </div>
        {renaming && renaming.kind === 'resource' && renaming.id === node.id && (
          <form className="flex items-center gap-1 px-2" style={{ paddingLeft: 20 + depth * 14 }}
            onSubmit={(event) => { event.preventDefault(); commitRename('resource', node.id, node.revision); }}>
            <input autoFocus value={renameValue}
              onChange={(event) => setRenameValue(event.target.value)}
              onKeyDown={(event) => { if (event.key === 'Escape') setRenaming(null); }}
              className="flex-1 min-w-0 bg-charcoal border border-hairline rounded px-2 py-1 text-xs text-linen" />
            <button type="submit" className="p-1 text-sage-green"><Check className="w-3.5 h-3.5" /></button>
            <button type="button" onClick={() => setRenaming(null)} className="p-1 text-sand"><X className="w-3.5 h-3.5" /></button>
          </form>
        )}
      </div>
    );
  };

  const renderRow = (node: ProjectTreeNode, depth: number): React.ReactElement => {
    if (node.kind === 'FOLDER') return renderFolderRow(node, depth);
    if (node.kind === 'DOCUMENT') return renderDocumentRow(node, depth);
    return renderResourceRow(node, depth);
  };

  const renderMovePicker = (): React.ReactElement | null => {
    if (!moving) return null;
    return (
      <div className="fixed inset-0 z-40 bg-black/60 flex items-start justify-center pt-28" onClick={() => setMoving(null)}>
        <div className="bg-mocha border border-hairline rounded-2xl w-80 p-4 shadow-warm-lg space-y-2"
          onClick={(event) => event.stopPropagation()}>
          <div className="flex items-center justify-between">
            <span className="text-xs font-semibold text-linen">Move &quot;{moving.display}&quot; to</span>
            <button onClick={() => setMoving(null)} className="text-sand hover:text-linen"><X className="w-4 h-4" /></button>
          </div>
          {moveTargets.length === 0 && (
            <p className="text-[11px] text-sand px-2 py-1.5">
              No valid folder here — items stay within their system root.
            </p>
          )}
          {moveTargets.map((entry) => {
            const depth = entry.path.split('/').length - 1;
            return (
              <button key={entry.folder.id}
                disabled={busy || excluded.has(entry.folder.id)}
                onClick={() => commitMove(entry.folder.id)}
                className="w-full text-left px-2 py-1.5 rounded-lg text-xs text-sand hover:bg-charcoal disabled:opacity-40 flex items-center gap-1.5"
                style={{ paddingLeft: 8 + depth * 12 }}
              >
                <Folder className="w-3.5 h-3.5 text-saffron" />
                {entry.path}
              </button>
            );
          })}
        </div>
      </div>
    );
  };

  const renderNewForm = (): React.ReactElement | null => {
    if (!newFormIn) return null;
    return (
      <FormEditor
        initialSchema={emptyFormSchema()}
        location={`new form in ${newFormIn.path}/`}
        saving={busy}
        onClose={() => setNewFormIn(null)}
        onSave={(schema) => createForm(newFormIn.folderId, schema)}
      />
    );
  };

  const renderPreview = (): React.ReactElement | null => {
    if (!preview) return null;

    if (preview.kind === 'FORM') {
      let schema: FormSchema;
      try {
        schema = JSON.parse(base64ToText(preview.contentBase64));
      } catch {
        schema = { title: preview.name.replace('.json', ''), fields: [] };
      }

      return (
            <FormEditor
              initialSchema={schema}
              location={`forms/${preview.name}`}
              saving={busy}
              onClose={() => setPreview(null)}
              onSave={async (newSchema) => {
                const json = JSON.stringify(newSchema, null, 2);
                const bytes = new TextEncoder().encode(json);
                const base64 = btoa(String.fromCharCode(...new Uint8Array(bytes)));
                await run(async () => {
                  const updated = await ProjectAPI.replaceResource(
                    projectId, preview.id, 'application/json', base64, preview.revision
                  );
                  setPreview(await ProjectAPI.getResource(projectId, updated.id));
                  await refetch();
                  setPreview(null);
                }, 'Failed to save form');
              }}
            />
      );
    }

    const isText = !preview.contentType || preview.contentType.startsWith('text/') ||
      preview.contentType.includes('json') || preview.contentType.includes('yaml') ||
      preview.contentType.includes('xml') || preview.contentType.includes('csv');
    const previewJson = preview.contentType?.includes('json') ? parseJson(base64ToText(preview.contentBase64)) : undefined;
    return (
      <div className="fixed inset-0 z-40 bg-black/70 backdrop-blur-sm flex items-center justify-center p-4">
        <div className="bg-mocha border border-hairline rounded-2xl w-full max-w-2xl p-5 shadow-warm-lg flex flex-col max-h-[85vh] space-y-3">
          <div className="flex items-center justify-between border-b border-hairline pb-3">
            <div className="flex items-center gap-2 min-w-0">
              <FileJson className="w-4 h-4 text-mineral-teal shrink-0" />
              <h2 className="text-sm font-bold text-linen truncate">{preview.name}</h2>
              <span className="text-[10px] px-1.5 py-0.5 rounded bg-charcoal border border-hairline text-sand">
                {preview.kind}
              </span>
            </div>
            <button onClick={() => setPreview(null)} className="text-sand hover:text-linen">
              <X className="w-4 h-4" />
            </button>
          </div>
          <div className="flex items-center gap-3 text-[10px] text-sand font-mono">
            <span>{preview.contentType || 'unknown'}</span>
            <span>{preview.sizeBytes} bytes</span>
            <span>sha256 {preview.sha256.slice(0, 12)}…</span>
          </div>
          <div className="flex-1 overflow-auto bg-charcoal rounded-xl border border-hairline p-3">
            {previewJson !== undefined ? (
              <JsonViewer data={previewJson} label="fields" height={384} defaultDepth={2} />
            ) : isText ? (
              <pre className="text-[11px] text-[#A8D8B9] whitespace-pre-wrap break-all font-mono max-h-96 overflow-auto">
                {base64ToText(preview.contentBase64)}
              </pre>
            ) : (
              <div className="text-xs text-sand text-center py-8">
                Binary file — use Download to save it locally.
              </div>
            )}
          </div>
          <div className="flex items-center justify-between pt-2">
            <label className="flex items-center gap-2 px-3 py-2 rounded-xl text-xs font-semibold bg-charcoal hover:bg-mocha-hover text-sand border border-hairline cursor-pointer">
              <FileUp className="w-3.5 h-3.5" />
              Replace Content
              <input type="file" className="hidden"
                onChange={(event) => {
                  const file = event.target.files?.[0];
                  if (file) void replacePreview(preview, file);
                }} />
            </label>
            <div className="flex gap-2">
              <button onClick={() => downloadPreview(preview)}
                className="flex items-center gap-1.5 px-3 py-2 rounded-xl text-xs font-semibold bg-charcoal hover:bg-mocha-hover text-sand border border-hairline">
                <Download className="w-3.5 h-3.5" />
                Download
              </button>
              <button onClick={() => setPreview(null)}
                className="px-3 py-2 rounded-xl text-xs font-semibold bg-saffron hover:bg-saffron-bright text-charcoal">
                Close
              </button>
            </div>
          </div>
        </div>
      </div>
    );
  };

  const renderNewResourceModal = (): React.ReactElement | null => {
    if (!newResource) return null;
    const targetEntry = newResource.folderId
      ? folderEntries.find((entry) => entry.folder.id === newResource.folderId)
      : undefined;
    const targetPath = targetEntry?.path;
    const targetDomain = targetPath ? domainOf(targetPath) : 'other';
    return (
      <div className="fixed inset-0 z-40 bg-black/70 backdrop-blur-sm flex items-center justify-center p-4">
        <div className="bg-mocha border border-hairline rounded-2xl w-full max-w-md p-5 shadow-warm-lg space-y-4">
          <div className="flex items-center justify-between border-b border-hairline pb-3">
            <div className="flex items-center gap-2 text-mineral-teal">
              <FileUp className="w-5 h-5" />
              <h2 className="font-bold text-sm text-linen">Import File{targetPath ? ` into ${targetPath}/` : ''}</h2>
            </div>
            <button onClick={() => setNewResource(null)} className="text-sand hover:text-linen">
              <X className="w-4 h-4" />
            </button>
          </div>
          {targetDomain === 'forms' && (
            <p className="text-[10px] text-mineral-teal bg-mineral-teal/10 border border-mineral-teal/30 rounded-lg px-3 py-2">
              forms/ only accepts FORM JSON files — the name is forced to *.json.
            </p>
          )}
          <div className="space-y-3">
            <div className="space-y-1.5">
              <label className="text-xs text-sand block font-medium">File Name</label>
              <input value={newResource.name}
                onChange={(event) => setNewResource({ ...newResource, name: event.target.value })}
                placeholder={targetDomain === 'forms' ? 'e.g. clearing_form.json' : 'e.g. clearing_form_schema.json'}
                className="w-full bg-charcoal border border-hairline rounded-xl px-3 py-2.5 text-xs text-linen focus:outline-none focus:border-mineral-teal" />
            </div>
            <div className="grid grid-cols-2 gap-3">
              <div className="space-y-1.5">
                <label className="text-xs text-sand block font-medium">Kind</label>
                <select value={newResource.kind}
                  disabled={targetDomain === 'forms'}
                  onChange={(event) => {
                    const kind = event.target.value as ResourceKind;
                    setNewResource({ ...newResource, kind,
                      contentType: kind === 'TOOL_SERVER' || kind === 'ENTITY_TYPE' ? 'application/yaml' : newResource.contentType });
                  }}
                  className="w-full bg-charcoal border border-hairline rounded-xl px-3 py-2.5 text-xs text-linen disabled:opacity-50">
                  <option value="FORM">FORM</option>
                  <option value="RESOURCE">RESOURCE</option>
                  <option value="TOOL_SERVER">TOOL_SERVER (MCP)</option>
                  <option value="ENTITY_TYPE">ENTITY_TYPE (Business Entity)</option>
                </select>
              </div>
              <div className="space-y-1.5">
                <label className="text-xs text-sand block font-medium">Content Type</label>
                <input value={newResource.contentType}
                  disabled={targetDomain === 'forms'}
                  onChange={(event) => setNewResource({ ...newResource, contentType: event.target.value })}
                  list="content-type-presets"
                  className="w-full bg-charcoal border border-hairline rounded-xl px-3 py-2.5 text-xs text-linen focus:outline-none focus:border-mineral-teal disabled:opacity-50" />
                <datalist id="content-type-presets">
                  <option value="application/json" />
                  <option value="application/yaml" />
                  <option value="text/plain" />
                  <option value="text/csv" />
                  <option value="application/pdf" />
                </datalist>
              </div>
            </div>
            <div className="space-y-1.5">
              <label className="text-xs text-sand block font-medium">File Content</label>
              <label className="flex items-center justify-center gap-2 px-3 py-6 rounded-xl bg-charcoal border border-dashed border-hairline text-[11px] text-sand cursor-pointer hover:border-mineral-teal">
                <FileUp className="w-4 h-4" />
                {newResource.contentBase64 ? 'Selected — choose another file to replace' : 'Click to select a file'}
                <input type="file" className="hidden"
                  onChange={async (event) => {
                    const file = event.target.files?.[0];
                    if (!file) return;
                    const base64 = await readFileAsBase64(file);
                    setNewResource((current) => current ? {
                      ...current,
                      name: current.name.trim() || file.name,
                      contentType: current.contentType === 'application/json' && !file.type
                        ? 'application/json' : (current.contentType || file.type || 'application/octet-stream'),
                      contentBase64: base64,
                    } : current);
                  }} />
              </label>
              {newResource.contentBase64 && (
                <p className="text-[10px] text-sage-green font-mono">
                  {Math.round(newResource.contentBase64.length * 0.75)} bytes staged
                </p>
              )}
            </div>
          </div>
          <div className="flex justify-end gap-2">
            <button onClick={() => setNewResource(null)}
              className="px-4 py-2 rounded-xl text-xs font-semibold bg-charcoal hover:bg-mocha-hover text-sand border border-hairline">
              Cancel
            </button>
            <button onClick={submitNewResource} disabled={busy}
              className="px-4 py-2 rounded-xl text-xs font-semibold bg-mineral-teal hover:bg-mineral-teal-bright text-[#101816] disabled:opacity-50">
              {busy ? <Loader2 className="w-3.5 h-3.5 inline animate-spin" /> : 'Import File'}
            </button>
          </div>
        </div>
      </div>
    );
  };

  return (
    <div className="space-y-3">
      <div className="flex items-center justify-between">
        <span className="text-[11px] font-semibold tracking-wider text-sand uppercase">
          Project
        </span>
        <div className="flex items-center gap-0.5">
          <button title="New Process" disabled={busy}
            onClick={onNewWorkflow}
            className="p-1 rounded hover:bg-charcoal text-sand hover:text-linen">
            <Plus className="w-3.5 h-3.5" />
          </button>
          <button title="Refresh Project Files" disabled={busy}
            onClick={() => void refetch()}
            className="p-1 rounded hover:bg-charcoal text-sand hover:text-linen">
            <RefreshCw className={`w-3.5 h-3.5 ${busy ? 'animate-spin' : ''}`} />
          </button>
        </div>
      </div>

      {actionError && (
        <div className="text-[11px] text-desert-rose bg-desert-rose/10 border border-desert-rose/30 rounded-lg px-3 py-2">
          {actionError}
        </div>
      )}
      {loadError && !actionError && (
        <div className="text-[11px] text-desert-rose bg-desert-rose/10 border border-desert-rose/30 rounded-lg px-3 py-2">
          {loadError}
        </div>
      )}

      {tree === null && !loadError && (
        <div className="text-xs text-sand text-center py-4 flex items-center justify-center gap-2">
          <Loader2 className="w-3.5 h-3.5 animate-spin" />
          Loading project files…
        </div>
      )}

      {tree !== null && tree.length === 0 && !loadError && (
        <div className="text-xs text-sand text-center p-4 bg-charcoal rounded-xl border border-hairline">
          <FolderTree className="w-4 h-4 mx-auto mb-1.5 text-sand" />
          No files yet. Import into the system folders or create a new process file.
        </div>
      )}

      {tree !== null && tree.length > 0 && (
        <div className="space-y-0.5">
          {tree.map((node) => renderRow(node, 0))}
        </div>
      )}

      {drafts.length > 0 && (
        <div className="pt-2 border-t border-hairline mt-2">
          <span className="text-[10px] font-semibold tracking-wider text-sand/80 uppercase block mb-1.5">
            Unsaved Drafts
          </span>
          <div className="space-y-1">
            {drafts.map((draft) => (
              <button key={draft.id}
                onClick={() => onSelectWorkflow(draft.id)}
                className={`w-full text-left p-2 rounded-lg border flex items-center gap-2 ${
                  draft.id === activeWorkflowId
                    ? 'bg-charcoal border-saffron/40'
                    : 'bg-mocha hover:bg-mocha-hover border-hairline'}`}
              >
                <span className="w-2 h-2 rounded-full bg-desert-rose shrink-0" />
                <FileText className="w-3.5 h-3.5 text-sand shrink-0" />
                <span className="text-xs truncate">{draft.name}</span>
              </button>
            ))}
          </div>
        </div>
      )}

      {/* Dialogs render on the body: the sidebar's stacking context would put them under the canvas. */}
      {createPortal(<>{renderMovePicker()}{renderNewResourceModal()}{renderPreview()}{renderNewForm()}</>, document.body)}
    </div>
  );
};