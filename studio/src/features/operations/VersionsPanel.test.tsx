import React, { act } from 'react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import type { DefinitionVersionDTO } from '@/api/engine';
import { buttons, byLabel, click, render, type } from '@/test/render';
import { commitUrl } from '@/lib/git/commitUrl';
import { VersionsPanel } from './VersionsPanel';

const api = vi.hoisted(() => ({ getVersions: vi.fn(), getVersionDiff: vi.fn(), rollbackProcess: vi.fn() }));
vi.mock('@/api/engine', () => ({ EngineAPI: api }));

const version = (patch: Partial<DefinitionVersionDTO>): DefinitionVersionDTO => ({
  version: 1, deploymentId: 'd1', checksum: 'c', schemaType: 'APL_NATIVE', createdAt: '2026-12-01T10:00:00Z',
  deployedBy: 'alice', origin: 'DEPLOY', rollbackOf: null, proposalId: null, comment: null, runningInstances: 0,
  current: false, ...patch,
});
const settle = () => act(async () => { await Promise.resolve(); await Promise.resolve(); });
const button = (container: Element, label: string) =>
  buttons(container).find((item) => item.textContent?.trim().includes(label));

afterEach(() => { vi.clearAllMocks(); document.body.innerHTML = ''; });

const open = async (canRollBack: boolean) => {
  api.getVersions.mockResolvedValue([
    version({ version: 2, deploymentId: 'd2', current: true, runningInstances: 3 }),
    version({ version: 1 }),
  ]);
  const container = render(<VersionsPanel projectId="p" processKeys={['loan']} canRollBack={canRollBack} />);
  click(button(container, 'Versions and rollback')!);
  await settle();
  return container;
};

describe('versions panel', () => {
  it('lists versions and offers no rollback to a viewer', async () => {
    const container = await open(false);
    expect(api.getVersions).toHaveBeenCalledWith('p', 'loan');
    expect(container.textContent).toContain('v2 (current)');
    expect(container.textContent).toContain('3 running');
    expect(button(container, 'Roll back')).toBeUndefined();
  });

  it('rolls back with a reason, against the version it saw as current', async () => {
    api.rollbackProcess.mockResolvedValue({});
    const container = await open(true);
    click(button(container, 'Roll back')!);
    expect(container.textContent).toContain('Deploy the source of v1 as v3');
    expect(container.textContent).toContain('3 running instances on v2 keep running there');
    expect(button(container, 'Roll back to v1')!.disabled).toBe(true);
    type(byLabel<HTMLInputElement>(container, 'Reason'), 'Wording regressed approvals');
    await settle();
    click(button(container, 'Roll back to v1')!);
    await settle();
    expect(api.rollbackProcess).toHaveBeenCalledWith('p', 'loan', 1, 'Wording regressed approvals', 2);
  });

  it('shows the source diff against the current version', async () => {
    api.getVersionDiff.mockResolvedValue({ from: 1, to: 2, identical: false, tooLarge: false, unified: '-a\n+b\n' });
    const container = await open(true);
    click(button(container, 'Diff vs current')!);
    await settle();
    expect(api.getVersionDiff).toHaveBeenCalledWith('p', 'loan', 1, 2);
    expect(byLabel(container, 'Source diff').textContent).toContain('+b');
  });

  it('shows the commit a version was deployed from, linked when the repository has a web URL', async () => {
    api.getVersions.mockResolvedValue([
      version({ version: 2, deploymentId: 'd2', current: true,
        source: { repository: 'https://github.com/acme/loans.git', ref: 'refs/heads/main',
          commit: '0123456789abcdef0123456789abcdef01234567' } }),
      version({ version: 1 }),
    ]);
    const container = render(<VersionsPanel projectId="p" processKeys={['loan']} canRollBack={false} />);
    click(button(container, 'Versions and rollback')!);
    await settle();
    expect(container.textContent).toContain('0123456');
    expect(container.textContent).toContain('on main');
    const link = container.querySelector('a[href]') as HTMLAnchorElement;
    expect(link.getAttribute('href')).toBe('https://github.com/acme/loans/commit/0123456789abcdef0123456789abcdef01234567');
    // A version deployed without a source shows nothing new.
    expect(container.querySelectorAll('[aria-label^="Deployed from commit"]')).toHaveLength(1);
  });
});

describe('commit links', () => {
  it('links only HTTPS repositories', () => {
    expect(commitUrl('https://gitlab.example.com/team/app', 'abc1234')).toBe('https://gitlab.example.com/team/app/commit/abc1234');
    expect(commitUrl('git@github.com:acme/loans.git', 'abc1234')).toBeNull();
    expect(commitUrl('http://git.local/acme/loans', 'abc1234')).toBeNull();
    expect(commitUrl(null, 'abc1234')).toBeNull();
  });
});
