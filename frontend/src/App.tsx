import { useDeferredValue, useEffect, useMemo, useRef, useState } from 'react';
import { api, demoName, describeError, useResource } from './api';
import type { DemoRun, Endpoint, EventDetail, EventSummary, State } from './api';
import { EndpointDialog } from './EndpointDialog';
import { Icon } from './Icons';
import { eventName, Inspection, localTime, StatusPill, statuses } from './Inspection';
import { CopyButton } from './Payload';

const POLL_MS = 1000;
const resultLimit = 100;

function endpointName(name: string) {
  return name === demoName ? 'Synthetic demo' : name;
}

export function App() {
  const [revision, setRevision] = useState(0);
  const [pickedEndpoint, setPickedEndpoint] = useState<string>();
  const [pickedEvent, setPickedEvent] = useState<{ endpoint: string; id: string }>();
  const [query, setQuery] = useState('');
  const deferredQuery = useDeferredValue(query);
  const [status, setStatus] = useState<State | ''>('');
  const [windowHours, setWindowHours] = useState('');
  const [navOpen, setNavOpen] = useState(false);
  const [dialog, setDialog] = useState<Endpoint | null>();
  const [demoRunning, setDemoRunning] = useState(false);
  const [actionError, setActionError] = useState('');
  const menuTrigger = useRef<HTMLButtonElement>(null);
  const endpointPicker = useRef<HTMLDivElement>(null);
  const requestedInspection = useRef<string | null>(null);
  const inspectionPanel = useRef<HTMLDivElement>(null);

  const endpointResource = useResource<Endpoint[]>('/api/endpoints', revision, 2500);
  const endpoints = endpointResource?.value ?? [];
  const selectedName = pickedEndpoint ?? endpoints[0]?.name;
  const selectedEndpoint = endpoints.find(endpoint => endpoint.name === selectedName);
  const since = useMemo(() => windowHours
    ? new Date(Date.now() - Number(windowHours) * 3_600_000).toISOString() : '', [windowHours]);
  const eventParams = new URLSearchParams({ limit: String(resultLimit) });
  if (deferredQuery.trim()) eventParams.set('q', deferredQuery.trim());
  if (status) eventParams.set('state', status);
  if (since) eventParams.set('since', since);
  const inboxPath = selectedName ? `/api/endpoints/${encodeURIComponent(selectedName)}/events?${eventParams}` : null;
  const eventResource = useResource<EventSummary[]>(inboxPath, revision, POLL_MS);
  const events = eventResource?.value ?? [];
  const activeId = pickedEvent?.endpoint === selectedName ? pickedEvent?.id : events[0]?.id;
  const detailResource = useResource<EventDetail>(activeId ? `/api/events/${activeId}` : null, revision, POLL_MS);
  const detail = detailResource?.value;
  const eventRemoved = detailResource?.status === 404;
  const networkError = endpointResource?.error || eventResource?.error || (!eventRemoved && detailResource?.error);
  const hookUrl = selectedName && selectedName !== demoName
    ? `${window.location.origin}/hooks/${selectedName}` : undefined;

  useEffect(() => {
    if (eventRemoved) {
      setPickedEvent(undefined);
      setRevision(current => current + 1);
    } else if (!pickedEvent && selectedName && activeId) {
      setPickedEvent({ endpoint: selectedName, id: activeId });
    }
  }, [activeId, eventRemoved, pickedEvent, selectedName]);

  useEffect(() => {
    if (detail && requestedInspection.current === detail.event.id) {
      requestedInspection.current = null;
      if (window.matchMedia('(max-width: 600px)').matches) inspectionPanel.current?.scrollIntoView({ block: 'start' });
    }
  }, [detail]);

  useEffect(() => {
    if (!navOpen) return;
    const active = endpointPicker.current?.querySelector<HTMLButtonElement>('[aria-current="page"]');
    const first = endpointPicker.current?.querySelector<HTMLButtonElement>('.endpoint-option');
    (active ?? first)?.focus();

    function closeOnEscape(event: KeyboardEvent) {
      if (event.key === 'Escape') {
        setNavOpen(false);
        menuTrigger.current?.focus();
      }
    }

    function closeOutside(event: Event) {
      if (event.target instanceof Node && !endpointPicker.current?.contains(event.target)) setNavOpen(false);
    }

    document.addEventListener('keydown', closeOnEscape);
    document.addEventListener('pointerdown', closeOutside);
    document.addEventListener('focusin', closeOutside);
    return () => {
      document.removeEventListener('keydown', closeOnEscape);
      document.removeEventListener('pointerdown', closeOutside);
      document.removeEventListener('focusin', closeOutside);
    };
  }, [navOpen]);

  function refresh() {
    setRevision(current => current + 1);
  }

  function showEndpoint(name: string, eventId?: string) {
    requestedInspection.current = null;
    setPickedEndpoint(name);
    setPickedEvent(eventId ? { endpoint: name, id: eventId } : undefined);
    setQuery('');
    setStatus('');
    setWindowHours('');
    setNavOpen(false);
  }

  function showCreate() {
    setNavOpen(false);
    setDialog(null);
  }

  async function runDemo() {
    setActionError('');
    setDemoRunning(true);
    try {
      const run = await api<DemoRun>('/api/demo', 'POST');
      showEndpoint(run.endpoint, run.eventId);
      refresh();
    } catch (error) {
      setActionError(describeError(error));
    } finally {
      setDemoRunning(false);
    }
  }

  return <div className="app-shell">
    <a className="skip-link" href="#workspace">Skip to workspace</a>
    <header className="topbar">
      <div className="brand"><span className="brand-mark"><Icon name="box" size={20} /></span><span>Webhook Inbox</span></div>
      <div className="endpoint-picker" ref={endpointPicker}>
        <button type="button" className="button outline endpoint-trigger" ref={menuTrigger}
          aria-label="Open endpoint navigation" aria-expanded={navOpen} aria-controls={navOpen ? 'endpoint-navigation' : undefined}
          onClick={() => setNavOpen(!navOpen)}>
          <Icon name={selectedName === demoName ? 'demo' : 'endpoint'} />
          <span>{selectedName ? endpointName(selectedName) : 'Endpoints'}</span>
          <Icon name="chevronDown" size={13} />
        </button>
        {navOpen && <nav className="endpoint-menu" id="endpoint-navigation" aria-label="Endpoints">
          <h2>Endpoints</h2>
          {endpoints.length === 0 && <p className="nav-empty">No endpoints yet</p>}
          {endpoints.map(endpoint => <button className="endpoint-option" type="button" key={endpoint.name}
            aria-current={endpoint.name === selectedName ? 'page' : undefined}
            onClick={() => { showEndpoint(endpoint.name); menuTrigger.current?.focus(); }}>
            <Icon name={endpoint.name === demoName ? 'demo' : 'endpoint'} />
            <span>{endpointName(endpoint.name)}</span>
            {endpoint.name === selectedName && <Icon name="check" size={14} />}
          </button>)}
        </nav>}
      </div>
      <span className={`live ${networkError ? 'offline' : !endpointResource ? 'connecting' : ''}`}><span className="status-dot" />
        {networkError ? 'Disconnected' : !endpointResource ? 'Connecting' : 'Live'}</span>
      <div className="topbar-actions">
        <button type="button" className="button outline icon compact-action" aria-label="New endpoint" title="New endpoint"
          onClick={showCreate}><Icon name="plus" /><span>New endpoint</span></button>
        {selectedEndpoint && selectedName !== demoName && <button type="button" className="button outline icon compact-action"
          aria-label="Configure" title="Configure endpoint" onClick={() => setDialog(selectedEndpoint)}>
          <Icon name="settings" /><span>Configure</span></button>}
        <button type="button" className="button primary demo-button" disabled={demoRunning}
          aria-label={demoRunning ? 'Starting demo' : 'Run synthetic demo'} title="Run synthetic demo"
          onClick={() => void runDemo()}>
          <Icon name="demo" /><span>{demoRunning ? 'Starting…' : 'Run demo'}</span>
        </button>
      </div>
    </header>
    <main id="workspace" className="main">
      <div className="workspace">
        <header className="workspace-heading">
          <div>
            <h1>{selectedName ? endpointName(selectedName) : 'Webhook inbox'}</h1>
            {hookUrl ? <div className="hook-link"><span className="method">POST</span><code>{hookUrl}</code>
              <CopyButton key={hookUrl} value={hookUrl} label="Copy URL" /></div> :
              <p>{selectedName === demoName ? 'Synthetic events sent through the local delivery queue.'
                : 'Capture and inspect webhook requests on this machine.'}</p>}
          </div>
          {selectedEndpoint && selectedName !== demoName && <span className="endpoint-mode">
            <Icon name={selectedEndpoint.destination ? 'arrow' : 'box'} size={15} />
            {selectedEndpoint.destination ? 'Forwarding enabled' : 'Capture only'}
          </span>}
        </header>
        {(actionError || networkError) && <div className="workspace-alert" role="alert">
          <span>{actionError || networkError}</span>
          {networkError && <button className="button quiet small" type="button" onClick={refresh}>Retry connection</button>}
        </div>}

        {selectedName ? <div className="workbench">
          <section className="inbox" aria-labelledby="inbox-title">
            <div className="inbox-head"><div className="inbox-heading">
              <h2 id="inbox-title">Inbox</h2>
              <span className="inbox-count">{events.length}{events.length === resultLimit ? '+' : ''}</span>
            </div>
              <label className="search"><Icon name="search" size={18} />
                <input type="search" placeholder="Search events…" aria-label="Search events" maxLength={120}
                  value={query} onChange={event => setQuery(event.target.value)} />
              </label>
              <div className="filters">
                <select aria-label="Delivery status" value={status} onChange={event => setStatus(event.target.value as State | '')}>
                  <option value="">All statuses</option>
                  {Object.entries(statuses).map(([value, label]) => <option value={value} key={value}>{label}</option>)}
                </select>
                <select aria-label="Received time" value={windowHours} onChange={event => setWindowHours(event.target.value)}>
                  <option value="">Any time</option><option value="1">Last hour</option><option value="24">Last 24 hours</option>
                  <option value="168">Last 7 days</option>
                </select>
              </div>
            </div>
            {events.length > 0 && <div className="log-columns" aria-hidden="true"><span>Event</span><span>Received</span></div>}
            <ul className="event-list" aria-label="Received events">
              {events.map(event => <li key={event.id}>
                <button type="button" className="event-row" aria-pressed={event.id === activeId}
                  onClick={() => {
                    if (event.id === activeId && detail) {
                      if (window.matchMedia('(max-width: 600px)').matches) inspectionPanel.current?.scrollIntoView({ block: 'start' });
                    } else {
                      requestedInspection.current = event.id;
                    }
                    setPickedEvent({ endpoint: event.endpoint, id: event.id });
                  }}>
                  <span className="event-row-top"><span className="event-row-name" title={eventName(event)}>{eventName(event)}</span>
                    <time dateTime={event.receivedAt}>{localTime(event.receivedAt)}</time></span>
                  <span className="event-row-bottom"><span className="event-row-id mono">{event.externalId ?? event.id.slice(0, 12)}</span>
                    <StatusPill event={event} /></span>
                </button>
              </li>)}
            </ul>
            {events.length === 0 && <div className="inbox-empty">
              <Icon name="box" size={23} />
              <p>{!eventResource ? 'Loading events…' : query || status || windowHours ? 'No matching events' : 'Waiting for a webhook'}</p>
              {eventResource && !query && !status && !windowHours && <span>Incoming requests will appear here.</span>}
            </div>}
          </section>
          {detail ? <div className="inspection-panel" ref={inspectionPanel}>
            <Inspection key={detail.event.id} detail={detail} onReplay={refresh} />
          </div> :
            <section className="detail-empty" aria-label="Event inspection"><span className="empty-icon"><Icon name="braces" size={29} /></span>
              <h2>{eventRemoved ? 'This event has expired' : activeId ? 'Loading request…' : 'No event selected'}</h2>
              {!activeId && <p>Select an incoming request to inspect its payload and delivery.</p>}
            </section>}
        </div> : <section className="workbench getting-started">
          <span className="empty-icon"><Icon name="box" size={33} /></span>
          <h2>{endpointResource?.error ? 'Workspace unavailable' : endpointResource ? 'Set up your first endpoint' : 'Loading workspace…'}</h2>
          {endpointResource && !endpointResource.error &&
            <p>Create a local endpoint to start capturing webhooks, or run the demo to see a delivery retry.</p>}
        </section>}
      </div>
    </main>
    {dialog !== undefined && <EndpointDialog endpoint={dialog} names={endpoints.map(endpoint => endpoint.name)}
      onDismiss={() => setDialog(undefined)} onSave={endpoint => {
        showEndpoint(endpoint.name);
        setDialog(undefined);
        refresh();
      }} />}
  </div>;
}
