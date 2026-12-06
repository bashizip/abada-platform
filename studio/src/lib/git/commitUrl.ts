/** Web page of a commit for an HTTPS repository URL (GitHub, GitLab, Gitea and Forgejo share /commit/<sha>). */
export function commitUrl(repository: string | null, commit: string): string | null {
  if (!repository || !/^https:\/\/[^/@\s]+\/\S+$/.test(repository)) return null;
  return `${repository.replace(/\.git$/, '').replace(/\/+$/, '')}/commit/${commit}`;
}
