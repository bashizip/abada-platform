import { createContext } from 'react';

/** The node kind whose sections are shown; scopes the remembered open/closed state of each section. */
export const SectionScope = createContext('node');

/**
 * The one section to show, as a page of its own (the agent dialog's tabs);
 * `null` shows every section as a foldable group.
 */
export const ActiveSection = createContext<string | null>(null);
