import React, { useRef, useState } from 'react';
import { createPortal } from 'react-dom';
import { AlertTriangle, Download, FolderInput, Loader2, X } from 'lucide-react';
import {
  ProjectAPI, ProjectImportAction, ProjectImportConflictError, ProjectImportResult,
} from '@/api/projects';

/**
 * Git sync G1: export the project as a ZIP of its folder, and import such a
 * folder back. Import always runs a dry run first and shows what it would do;
 * nothing is written until the user confirms, and a conflict writes nothing.
 */
interface ProjectArchiveControlsProps {
  projectId: string;
  disabled?: boolean;
  onImported: () => void;
}

const ACTION_LABELS: Record<ProjectImportAction, string> = {
  CREATE: 'New',
  UPDATE: 'Updated',
  UNCHANGED: 'Unchanged',
  KEEP_STUDIO: 'Kept (changed in Studio)',
  CONFLICT: 'Conflict',
};

const download = (blob: Blob, fileName: string): void => {
  const url = URL.createObjectURL(blob);
  const link = document.createElement('a');
  link.href = url;
  link.download = fileName;
  document.body.appendChild(link);
  link.click();
  link.remove();
  setTimeout(() => URL.revokeObjectURL(url), 0);
};

type ReviewState =
  | { kind: 'plan'; file: File; plan: ProjectImportResult }
  | { kind: 'conflicts'; message: string; conflicts: { path: string; reason: string }[] }
  | { kind: 'done'; result: ProjectImportResult };

const countByAction = (result: ProjectImportResult): Partial<Record<ProjectImportAction, number>> => {
  const counts: Partial<Record<ProjectImportAction, number>> = {};
  for (const entry of result.entries) counts[entry.action] = (counts[entry.action] ?? 0) + 1;
  return counts;
};

export const ProjectArchiveControls: React.FC<ProjectArchiveControlsProps> = ({
  projectId, disabled = false, onImported,
}) => {
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const [review, setReview] = useState<ReviewState | null>(null);
  const input = useRef<HTMLInputElement>(null);

  const guard = async (operation: () => Promise<void>): Promise<void> => {
    if (busy) return;
    setBusy(true);
    setError(null);
    try {
      await operation();
    } catch (reason) {
      if (reason instanceof ProjectImportConflictError) {
        setReview({ kind: 'conflicts', message: reason.message, conflicts: reason.conflicts });
      } else {
        setError(reason instanceof Error ? reason.message : String(reason));
      }
    } finally {
      setBusy(false);
    }
  };

  const exportProject = (): Promise<void> => guard(async () => {
    const { blob, fileName } = await ProjectAPI.exportArchive(projectId);
    download(blob, fileName);
  });

  const planImport = (file: File): Promise<void> => guard(async () => {
    const plan = await ProjectAPI.importArchive(projectId, file, true);
    setReview({ kind: 'plan', file, plan });
  });

  const confirmImport = (file: File): Promise<void> => guard(async () => {
    const result = await ProjectAPI.importArchive(projectId, file, false);
    setReview({ kind: 'done', result });
    onImported();
  });

  const renderSummary = (result: ProjectImportResult): React.ReactElement => {
    const counts = countByAction(result);
    const changed = result.entries.filter((entry) => entry.action !== 'UNCHANGED');
    return (
      <div className="space-y-3 text-xs text-linen">
        <ul className="grid grid-cols-2 gap-1.5">
          {(Object.keys(ACTION_LABELS) as ProjectImportAction[])
            .filter((action) => counts[action])
            .map((action) => (
              <li key={action} className="bg-charcoal border border-hairline rounded-lg px-2.5 py-1.5">
                {ACTION_LABELS[action]}: <strong>{counts[action]}</strong>
              </li>
            ))}
          {result.createdFolders.length > 0 && (
            <li className="bg-charcoal border border-hairline rounded-lg px-2.5 py-1.5">
              New folders: <strong>{result.createdFolders.length}</strong>
            </li>
          )}
        </ul>
        {changed.length > 0 && (
          <ul className="max-h-48 overflow-auto space-y-1 font-mono text-[11px]">
            {changed.map((entry) => (
              <li key={entry.path} title={entry.reason ?? undefined}>
                <span className="text-sand">{ACTION_LABELS[entry.action]}</span> {entry.path}
              </li>
            ))}
          </ul>
        )}
        {result.ignored.length > 0 && (
          <p className="text-[11px] text-sand">
            Ignored (outside the project folders): {result.ignored.join(', ')}
          </p>
        )}
        {result.notInImport.length > 0 && (
          <p className="text-[11px] text-sand">
            {result.notInImport.length} file(s) in Studio are not in the folder; they stay as they are.
          </p>
        )}
      </div>
    );
  };

  const renderReview = (): React.ReactElement | null => {
    if (!review) return null;
    const title = review.kind === 'plan' ? 'Import project folder'
      : review.kind === 'done' ? 'Project folder imported' : 'Import refused';
    return (
      <div className="fixed inset-0 z-40 bg-black/70 backdrop-blur-sm flex items-center justify-center p-4">
        <div role="dialog" aria-label={title}
          className="bg-mocha border border-hairline rounded-2xl w-full max-w-lg p-5 shadow-warm-lg space-y-4">
          <div className="flex items-center justify-between border-b border-hairline pb-3">
            <div className="flex items-center gap-2 text-mineral-teal">
              {review.kind === 'conflicts'
                ? <AlertTriangle className="w-5 h-5 text-desert-rose" />
                : <FolderInput className="w-5 h-5" />}
              <h2 className="font-bold text-sm text-linen">{title}</h2>
            </div>
            <button aria-label="Close" onClick={() => setReview(null)} className="text-sand hover:text-linen">
              <X className="w-4 h-4" />
            </button>
          </div>
          {review.kind === 'plan' && (
            <>
              <p className="text-[11px] text-sand">
                {review.file.name}: nothing has been written yet. Changes made in Studio since the export are
                never overwritten.
              </p>
              {renderSummary(review.plan)}
            </>
          )}
          {review.kind === 'done' && (
            <>
              {renderSummary(review.result)}
              <p className="text-[11px] text-sand">
                Export again to get the new base before the next import.
              </p>
            </>
          )}
          {review.kind === 'conflicts' && (
            <>
              <p className="text-[11px] text-desert-rose">{review.message}</p>
              <ul className="max-h-48 overflow-auto space-y-1 font-mono text-[11px] text-linen">
                {review.conflicts.map((conflict) => (
                  <li key={conflict.path}>{conflict.path} <span className="text-sand">— {conflict.reason}</span></li>
                ))}
              </ul>
            </>
          )}
          {error && <p className="text-[11px] text-desert-rose">{error}</p>}
          <div className="flex justify-end gap-2 pt-1">
            <button onClick={() => setReview(null)}
              className="px-4 py-2 rounded-xl text-xs font-semibold bg-charcoal hover:bg-mocha-hover text-sand border border-hairline">
              {review.kind === 'plan' ? 'Cancel' : 'Close'}
            </button>
            {review.kind === 'plan' && (
              <button disabled={busy || review.plan.entries.every((entry) => entry.action === 'UNCHANGED'
                || entry.action === 'KEEP_STUDIO') && review.plan.createdFolders.length === 0}
                onClick={() => void confirmImport(review.file)}
                className="px-4 py-2 rounded-xl text-xs font-semibold bg-mineral-teal hover:bg-mineral-teal-bright text-[#101816] disabled:opacity-50">
                {busy ? <Loader2 className="w-3.5 h-3.5 inline animate-spin" /> : 'Import'}
              </button>
            )}
          </div>
        </div>
      </div>
    );
  };

  return (
    <>
      <button title="Export project folder (ZIP)" aria-label="Export project folder" disabled={disabled || busy}
        onClick={() => void exportProject()}
        className="p-1 rounded hover:bg-charcoal text-sand hover:text-linen">
        <Download className="w-3.5 h-3.5" />
      </button>
      <button title="Import project folder (ZIP)" aria-label="Import project folder" disabled={disabled || busy}
        onClick={() => input.current?.click()}
        className="p-1 rounded hover:bg-charcoal text-sand hover:text-linen">
        {busy ? <Loader2 className="w-3.5 h-3.5 animate-spin" /> : <FolderInput className="w-3.5 h-3.5" />}
      </button>
      <input ref={input} type="file" accept=".zip,application/zip" className="hidden" data-testid="project-import-file"
        onChange={(event) => {
          const file = event.target.files?.[0];
          event.target.value = '';
          if (file) void planImport(file);
        }} />
      {error && !review && createPortal(
        <div role="alert" className="fixed bottom-4 right-4 z-40 max-w-sm text-[11px] text-desert-rose bg-mocha border border-desert-rose/30 rounded-lg px-3 py-2 shadow-warm-lg">
          {error}
          <button aria-label="Dismiss" onClick={() => setError(null)} className="ml-2 text-sand hover:text-linen">
            <X className="w-3 h-3 inline" />
          </button>
        </div>, document.body)}
      {createPortal(renderReview(), document.body)}
    </>
  );
};
