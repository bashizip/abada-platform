import { act } from 'react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { byLabel, click, render } from '@/test/render';
import type { ProjectImportResult } from '@/api/projects';

const plan: ProjectImportResult = {
  applied: false,
  entries: [
    { path: 'forms/approve.json', type: 'FORM', action: 'UPDATE', reason: null },
    { path: 'processes/loan.apl.yaml', type: 'DOCUMENT', action: 'CREATE', reason: null },
    { path: 'processes/triage.apl.yaml', type: 'DOCUMENT', action: 'UNCHANGED', reason: null },
  ],
  createdFolders: ['processes/lending'],
  ignored: ['README.md'],
  notInImport: [],
};

const importArchive = vi.fn(async (_projectId: string, _file: Blob, dryRun: boolean) =>
  ({ ...plan, applied: !dryRun }));
const exportArchive = vi.fn(async () => ({ blob: new Blob(['zip']), fileName: 'loans.zip' }));

vi.mock('@/api/projects', async (importOriginal) => {
  const actual = await importOriginal<typeof import('@/api/projects')>();
  return { ...actual, ProjectAPI: { importArchive, exportArchive } };
});

const { ProjectArchiveControls } = await import('./ProjectArchiveControls');
const { ProjectImportConflictError } = await import('@/api/projects');

const settle = () => act(async () => { for (let i = 0; i < 4; i++) await Promise.resolve(); });

const choose = async (container: HTMLElement) => {
  const input = container.querySelector('[data-testid="project-import-file"]') as HTMLInputElement;
  const file = new File(['zip'], 'loans.zip', { type: 'application/zip' });
  Object.defineProperty(input, 'files', { value: [file], configurable: true });
  await act(async () => { input.dispatchEvent(new Event('change', { bubbles: true })); });
  await settle();
};

afterEach(() => {
  document.body.innerHTML = '';
  importArchive.mockClear();
  exportArchive.mockClear();
});

describe('project folder import and export', () => {
  it('shows the dry-run plan and imports only after confirmation', async () => {
    const onImported = vi.fn();
    const container = render(<ProjectArchiveControls projectId="p1" onImported={onImported} />);
    await choose(container);

    expect(importArchive).toHaveBeenCalledTimes(1);
    expect(importArchive.mock.calls[0][2]).toBe(true);
    expect(document.body.textContent).toContain('nothing has been written yet');
    expect(document.body.textContent).toContain('processes/loan.apl.yaml');
    expect(document.body.textContent).toContain('Ignored (outside the project folders): README.md');
    expect(onImported).not.toHaveBeenCalled();

    const confirm = Array.from(document.body.querySelectorAll('button'))
      .find((button) => button.textContent === 'Import')!;
    click(confirm);
    await settle();
    expect(importArchive).toHaveBeenCalledTimes(2);
    expect(importArchive.mock.calls[1][2]).toBe(false);
    expect(onImported).toHaveBeenCalledTimes(1);
    expect(document.body.textContent).toContain('Project folder imported');
  });

  it('lists the conflicting paths when the import is refused', async () => {
    importArchive.mockImplementationOnce(async () => {
      throw new ProjectImportConflictError('1 file(s) changed in Studio since they were exported',
        [{ path: 'processes/loan.apl.yaml', reason: 'changed in Studio and in the folder since the export' }]);
    });
    const container = render(<ProjectArchiveControls projectId="p1" onImported={() => undefined} />);
    await choose(container);
    expect(document.body.textContent).toContain('Import refused');
    expect(document.body.textContent).toContain('processes/loan.apl.yaml');
  });

  it('downloads the export', async () => {
    const createObjectURL = vi.fn(() => 'blob:x');
    Object.assign(URL, { createObjectURL, revokeObjectURL: vi.fn() });
    const anchorClick = vi.spyOn(HTMLAnchorElement.prototype, 'click').mockImplementation(() => undefined);
    const container = render(<ProjectArchiveControls projectId="p1" onImported={() => undefined} />);
    click(byLabel(container, 'Export project folder'));
    await settle();
    expect(exportArchive).toHaveBeenCalledWith('p1');
    expect(createObjectURL).toHaveBeenCalled();
    expect(anchorClick).toHaveBeenCalled();
    anchorClick.mockRestore();
  });
});
