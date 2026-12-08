import { useState } from 'react';
import type { Attempt, EventDetail, EventSummary, State } from './api';
import { api, describeError } from './api';
import { Icon } from './Icons';
import { CopyButton, Payload } from './Payload';

export const statuses: Record<State, string> = {
  CAPTURED: 'Captured',
  QUEUED: 'Queued',
  RUNNING: 'Delivering',
  DELIVERED: 'Delivered',
  DEAD_LETTER: 'Dead letter',
};

const outcomes: Record<string, string> = {
  HTTP_ERROR: 'HTTP error',
  NETWORK_ERROR: 'Network error',
  TIMEOUT: 'Timed out',
  LEASE_EXPIRED: 'Worker lease expired',
  DESTINATION_NOT_ALLOWED: 'Destination blocked',
  DELIVERED: 'Delivered',
};

const timeFormat = new Intl.DateTimeFormat('en', { hour: '2-digit', minute: '2-digit', second: '2-digit', hour12: false });
const dateFormat = new Intl.DateTimeFormat('en', { month: 'short', day: 'numeric' });

export function localTime(iso: string) {
  return timeFormat.format(new Date(iso));
}

function fullTime(iso: string) {
  return `${dateFormat.format(new Date(iso))}, ${localTime(iso)}`;
}

export function eventName(event: EventSummary) {
  return event.eventType || 'Webhook event';
}

export function StatusPill({ event }: { event: EventSummary }) {
  const label = event.state === 'QUEUED' && event.attempt > 0 ? 'Retry scheduled' : statuses[event.state];
  return <span className={`badge state-${event.state.toLowerCase()}`}><span className="status-dot" />{label}</span>;
}

function duration(attempt: Attempt) {
  return Math.max(0, Date.parse(attempt.finishedAt) - Date.parse(attempt.startedAt));
}

function AttemptRow({ attempt }: { attempt: Attempt }) {
  const success = attempt.outcome === 'DELIVERED';
  return <li className="attempt-row">
    <span className={`attempt-marker ${success ? 'success' : 'failure'}`} />
    <div className="attempt-content">
      <div className="attempt-primary">
        <strong>Attempt {attempt.attempt}</strong>
        {attempt.run > 1 && <span className="muted">Run {attempt.run}</span>}
        <span className={`attempt-outcome ${success ? 'success' : 'failure'}`}>
          {attempt.httpStatus ?? outcomes[attempt.outcome] ?? attempt.outcome}
        </span>
      </div>
      <div className="attempt-meta"><time dateTime={attempt.startedAt}>{localTime(attempt.startedAt)}</time>
        <span aria-hidden="true">·</span><span>{duration(attempt)} ms</span></div>
      {attempt.response && <details className="response-preview">
        <summary>Response preview{attempt.response.truncated ? ' (truncated)' : ''}</summary>
        <pre tabIndex={0}>{attempt.response.body || 'Empty response body'}</pre>
      </details>}
    </div>
  </li>;
}

export function Inspection({ detail, onReplay }: { detail: EventDetail; onReplay: () => void }) {
  const { event } = detail;
  const [section, setSection] = useState<'payload' | 'headers'>('payload');
  const [replaying, setReplaying] = useState(false);
  const [error, setError] = useState('');
  const bytes = new TextEncoder().encode(detail.payload).length;

  async function replay() {
    setError('');
    setReplaying(true);
    try {
      await api<EventSummary>(`/api/events/${event.id}/replay`, 'POST');
      onReplay();
    } catch (failure) {
      setError(describeError(failure));
    } finally {
      setReplaying(false);
    }
  }

  return <article className="inspection" aria-label="Event inspection">
    <header className="inspection-heading">
      <div className="event-label"><span className="method">POST</span><StatusPill event={event} /></div>
      <div className="inspection-title">
        <h2 title={eventName(event)}>{eventName(event)}</h2>
        {event.state === 'DEAD_LETTER' && <button className="button outline" type="button"
          disabled={replaying} onClick={() => void replay()}><Icon name="replay" />{replaying ? 'Queuing…' : 'Replay event'}</button>}
      </div>
      <p className="event-id mono" title={event.externalId ?? event.id}>{event.externalId ?? event.id}</p>
      <div className="event-facts">
        <span><Icon name="clock" size={14} /> <time dateTime={event.receivedAt}>{fullTime(event.receivedAt)}</time></span>
        <span>{bytes.toLocaleString('en')} B</span>
        {detail.destination && <span title={event.id}>Run {event.run} · {event.attempt}/{detail.maxAttempts} attempts</span>}
      </div>
      {error && <p className="inline-error" role="alert">{error}</p>}
    </header>
    <div className="inspection-body">
      <div className="request-panel">
        <div className="request-tabs" role="group" aria-label="Inspect request">
          <button type="button" aria-pressed={section === 'payload'} onClick={() => setSection('payload')}>
            <Icon name="braces" />Payload
          </button>
          <button type="button" aria-pressed={section === 'headers'} onClick={() => setSection('headers')}>
            <Icon name="layers" />Headers <span className="tab-count">{Object.keys(detail.headers).length}</span>
          </button>
        </div>
        {section === 'payload' ? <Payload raw={detail.payload} contentType={detail.contentType} /> :
          <div className="headers-panel">
            <div className="headers-title"><span>Stored request headers</span>
              <CopyButton value={JSON.stringify(detail.headers, null, 2)} label="Copy headers" /></div>
            <dl>{Object.entries(detail.headers).map(([name, values]) => <div key={name}>
              <dt>{name}</dt><dd>{values.join(', ')}</dd>
            </div>)}</dl>
            {Object.keys(detail.headers).length === 0 && <p className="muted">No headers were stored.</p>}
          </div>}
      </div>

      <section className="delivery" aria-labelledby="delivery-title">
        <div className="delivery-heading">
          <div><h3 id="delivery-title">Delivery attempts</h3>
            <p className="destination-label mono">{detail.destination === 'demo:receiver' ? 'Synthetic receiver'
              : detail.destination || 'Capture only'}</p></div>
          {event.state === 'QUEUED' && detail.scheduledAt && <span className="schedule">
            <Icon name="clock" size={14} />{event.attempt > 0 ? 'Next retry' : 'Queued for'} {localTime(detail.scheduledAt)}
          </span>}
          {event.state === 'RUNNING' && <span className="schedule"><Icon name="clock" size={14} />Attempt in progress</span>}
        </div>
        {detail.history.length ? <ol className="attempts" aria-label="Recorded attempts">
          {detail.history.map(attempt => <AttemptRow key={`${attempt.run}:${attempt.attempt}`} attempt={attempt} />)}
        </ol> : <p className="muted delivery-empty">{detail.destination ? 'Waiting for the first attempt.' : 'This endpoint captures requests for inspection.'}</p>}
      </section>
    </div>
  </article>;
}
