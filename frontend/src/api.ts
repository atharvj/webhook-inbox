import { useEffect, useState } from 'react';

export type SigningScheme = 'UNSIGNED' | 'STANDARD' | 'GITHUB';
export type State = 'CAPTURED' | 'QUEUED' | 'RUNNING' | 'DELIVERED' | 'DEAD_LETTER';

export interface Endpoint {
  name: string;
  destination: string | null;
  maxAttempts: number;
  signingScheme: SigningScheme;
}

export interface EventSummary {
  id: string;
  endpoint: string;
  externalId: string | null;
  eventType: string | null;
  receivedAt: string;
  state: State;
  run: number;
  attempt: number;
}

export interface Attempt {
  run: number;
  attempt: number;
  startedAt: string;
  finishedAt: string;
  outcome: string;
  httpStatus: number | null;
  response: { contentType: string; body: string; truncated: boolean } | null;
}

export interface EventDetail {
  event: EventSummary;
  contentType: string;
  payload: string;
  headers: Record<string, string[]>;
  destination: string | null;
  maxAttempts: number;
  startedAt: string | null;
  scheduledAt: string | null;
  leaseUntil: string | null;
  history: Attempt[];
}

export interface DemoRun {
  endpoint: string;
  eventId: string;
}

export const demoName = '_demo';

class ApiError extends Error {
  constructor(message: string, readonly status: number) {
    super(message);
  }
}

export async function api<T>(path: string, method = 'GET', data?: unknown, signal?: AbortSignal): Promise<T> {
  const headers: Record<string, string> = { Accept: 'application/json', 'X-Webhook-Inbox-Client': '1' };
  if (data !== undefined) headers['Content-Type'] = 'application/json';
  const response = await fetch(path, { method, headers, body: data === undefined ? undefined : JSON.stringify(data), signal });
  if (!response.ok) {
    const problem = await response.json().catch(() => null);
    throw new ApiError(problem?.detail || `Request failed (HTTP ${response.status}).`, response.status);
  }
  return response.json() as Promise<T>;
}

interface Snapshot<T> {
  path: string;
  value?: T;
  error?: string;
  status?: number;
}

export function useResource<T>(path: string | null, revision: number, interval = 0) {
  const [snapshot, setSnapshot] = useState<Snapshot<T>>();

  useEffect(() => {
    if (!path) return;
    const controller = new AbortController();
    let timer: ReturnType<typeof setTimeout>;

    async function refresh(url: string) {
      try {
        const value = await api<T>(url, 'GET', undefined, controller.signal);
        if (!controller.signal.aborted) setSnapshot({ path: url, value });
      } catch (error) {
        if (!controller.signal.aborted) {
          const status = error instanceof ApiError ? error.status : undefined;
          setSnapshot(previous => ({
            path: url,
            value: status !== 404 && previous?.path === url ? previous.value : undefined,
            error: describeError(error),
            status,
          }));
        }
      } finally {
        if (!controller.signal.aborted && interval) timer = setTimeout(() => void refresh(url), interval);
      }
    }

    void refresh(path);
    return () => {
      controller.abort();
      clearTimeout(timer);
    };
  }, [path, revision, interval]);

  return path !== null && snapshot?.path === path ? snapshot : undefined;
}

export function describeError(error: unknown) {
  return error instanceof Error && !(error instanceof TypeError)
    ? error.message : 'Could not reach Webhook Inbox. Requests will retry automatically.';
}
