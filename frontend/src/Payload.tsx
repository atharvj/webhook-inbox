import { Fragment, useState } from 'react';
import { Icon } from './Icons';

const tokens = /"(?:\\.|[^"\\])*"|[{}\[\]:,]|[^\s{}\[\]:,]+/g;
const highlights = /("(?:\\.|[^"\\])*")(?=\s*:)|("(?:\\.|[^"\\])*")|\b(true|false|null)\b|(-?\d[\d.eE+-]*)/g;

function formatJson(raw: string) {
  const parts = raw.match(tokens) ?? [];
  let result = '';
  let depth = 0;
  const line = () => '\n' + '  '.repeat(depth);
  parts.forEach((part, index) => {
    const previous = parts[index - 1];
    const next = parts[index + 1];
    switch (part) {
      case '{':
      case '[':
        result += part;
        depth++;
        if (next !== '}' && next !== ']') result += line();
        break;
      case '}':
      case ']':
        depth--;
        if (previous !== '{' && previous !== '[') result += line();
        result += part;
        break;
      case ',':
        result += ',' + line();
        break;
      case ':':
        result += ': ';
        break;
      default:
        result += part;
    }
  });
  return result;
}

function colorize(line: string) {
  let cursor = 0;
  return [...line.matchAll(highlights)].map((match, index) => {
    const prefix = line.slice(cursor, match.index);
    cursor = match.index + match[0].length;
    const style = match[1] ? 'key' : match[2] ? 'string' : 'value';
    return <Fragment key={index}>{prefix}<span className={style}>{match[0]}</span></Fragment>;
  }).concat(<Fragment key="end">{line.slice(cursor)}</Fragment>);
}

export function CopyButton({ value, label }: { value: string; label: string }) {
  const [notice, setNotice] = useState('');
  async function copy() {
    try {
      await navigator.clipboard.writeText(value);
      setNotice('Copied');
    } catch {
      setNotice('Copy failed');
    }
  }

  return <button className="button quiet small" type="button" onClick={() => void copy()} aria-label={label}>
    <Icon name={notice === 'Copied' ? 'check' : 'copy'} size={14} /><span aria-live="polite">{notice || label}</span>
  </button>;
}

export function Payload({ raw, contentType }: { raw: string; contentType: string }) {
  const [showRaw, setShowRaw] = useState(false);
  const highlight = !showRaw && raw.length <= 32_768;
  const content = highlight ? formatJson(raw) : raw;
  const lines = highlight ? content.split('\n') : [];

  return <div className="code-frame">
    <div className="code-bar">
      <span className="mono">{contentType}</span>
      <div className="code-actions">
        <button type="button" className="button quiet small" onClick={() => setShowRaw(!showRaw)}
          aria-pressed={showRaw} disabled={raw.length > 32_768}>Raw</button>
        <CopyButton value={raw} label="Copy payload" />
      </div>
    </div>
    <pre className="payload" tabIndex={0} aria-label={highlight ? 'Formatted JSON payload' : 'Raw JSON payload'}><code>
      {highlight ? lines.map((line, index) => <span className="code-line" key={index}>
        <span className="line-number" aria-hidden="true">{index + 1}</span><span>{colorize(line)}</span>
      </span>) : content}
    </code></pre>
  </div>;
}
