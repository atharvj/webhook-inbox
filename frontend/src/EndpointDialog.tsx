import { useEffect, useRef, useState } from 'react';
import type { FormEvent } from 'react';
import { api, describeError } from './api';
import type { Endpoint, SigningScheme } from './api';
import { Icon } from './Icons';

export function EndpointDialog({ endpoint, names, onDismiss, onSave }: {
  endpoint: Endpoint | null;
  names: string[];
  onDismiss: () => void;
  onSave: (endpoint: Endpoint) => void;
}) {
  const dialog = useRef<HTMLDialogElement>(null);
  const [name, setName] = useState(endpoint?.name ?? '');
  const [destination, setDestination] = useState(endpoint?.destination ?? '');
  const [maxAttempts, setMaxAttempts] = useState(String(endpoint?.maxAttempts ?? 5));
  const [signingScheme, setSigningScheme] = useState<SigningScheme>(endpoint?.signingScheme ?? 'UNSIGNED');
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');

  useEffect(() => {
    dialog.current?.showModal();
  }, []);

  async function save(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    const slug = name.trim();
    if (!endpoint && names.includes(slug)) {
      setError('An endpoint with this name already exists.');
      return;
    }
    setBusy(true);
    setError('');
    try {
      onSave(await api<Endpoint>(`/api/endpoints/${encodeURIComponent(slug)}`, 'PUT', {
        destination: destination.trim() || null, maxAttempts: Number(maxAttempts), signingScheme,
      }));
    } catch (failure) {
      setError(describeError(failure));
      setBusy(false);
    }
  }

  return <dialog ref={dialog} className="endpoint-dialog" aria-labelledby="endpoint-dialog-title"
    onCancel={event => { event.preventDefault(); onDismiss(); }}>
    <form onSubmit={event => void save(event)}>
      <div className="dialog-heading">
        <div><h2 id="endpoint-dialog-title">{endpoint ? 'Configure endpoint' : 'Create endpoint'}</h2>
          <p>Choose where to capture and forward webhook requests.</p></div>
        <button className="button icon quiet" type="button" aria-label="Close configuration" onClick={onDismiss}>
          <Icon name="close" />
        </button>
      </div>
      <div className="form-fields">
        <label>Endpoint name
          <input value={name} onChange={event => setName(event.target.value)} placeholder="payments-dev"
            pattern="[a-z0-9][a-z0-9_\-]{0,63}" required readOnly={!!endpoint} />
        </label>
        <label>Forwarding destination <span className="optional">optional</span>
          <input type="url" value={destination} onChange={event => setDestination(event.target.value)}
            placeholder="http://127.0.0.1:9090/events" />
          <small>Use a configured loopback port. Leave blank for capture only.</small>
        </label>
        <div className="form-columns">
          <label>Maximum attempts
            <input type="number" min={1} max={20} required value={maxAttempts}
              onChange={event => setMaxAttempts(event.target.value)} />
          </label>
          <label>Signature verification
            <select value={signingScheme} onChange={event => setSigningScheme(event.target.value as SigningScheme)}>
              <option value="UNSIGNED">Unsigned</option>
              <option value="STANDARD">Standard Webhooks</option>
              <option value="GITHUB">GitHub HMAC</option>
            </select>
          </label>
        </div>
        {signingScheme !== 'UNSIGNED' && <p className="form-help">
          Add an owner-only secret file named <code>{name || 'endpoint-name'}</code> to the server’s signing-secret directory.
        </p>}
        {error && <p className="inline-error" role="alert">{error}</p>}
      </div>
      <div className="dialog-actions">
        <button className="button outline" type="button" onClick={onDismiss}>Cancel</button>
        <button className="button primary" type="submit" disabled={busy}>
          {busy ? 'Saving…' : endpoint ? 'Save changes' : 'Create endpoint'}
        </button>
      </div>
    </form>
  </dialog>;
}
