import type { ReactNode } from 'react';

const shapes: Record<string, ReactNode> = {
  box: <><path d="M4 5.5h16l2 9v4a1 1 0 0 1-1 1H3a1 1 0 0 1-1-1v-4l2-9Z"/><path d="M2 14h6l2 2h4l2-2h6M8 9h8"/></>,
  plus: <path d="M12 5v14M5 12h14"/>,
  chevron: <path d="m9 18 6-6-6-6"/>,
  chevronDown: <path d="m6 9 6 6 6-6"/>,
  search: <><circle cx="10.5" cy="10.5" r="5.5"/><path d="m15 15 4 4"/></>,
  endpoint: <><path d="M7 3v4m5-4v4M5 7h9v3a4.5 4.5 0 0 1-9 0V7Zm4.5 8v3a3 3 0 0 0 3 3H19"/><circle cx="19" cy="21" r="1.5"/></>,
  demo: <><path d="M9 2h6M10 2v7l-5 8a3 3 0 0 0 2.6 4.5h8.8A3 3 0 0 0 19 17l-5-8V2M8 14h8"/><path d="M10 17h.01M14 18h.01"/></>,
  settings: <><path d="M4 7h16M4 17h16"/><circle cx="9" cy="7" r="2.5" fill="currentColor" stroke="none"/><circle cx="15" cy="17" r="2.5" fill="currentColor" stroke="none"/></>,
  clock: <><circle cx="12" cy="12" r="9"/><path d="M12 7v5l3 2"/></>,
  copy: <><rect x="8" y="8" width="12" height="12" rx="2"/><path d="M16 8V5a1 1 0 0 0-1-1H5a1 1 0 0 0-1 1v10a1 1 0 0 0 1 1h3"/></>,
  check: <path d="m5 12 4 4L19 6"/>,
  close: <path d="m6 6 12 12M18 6 6 18"/>,
  menu: <path d="M4 6h16M4 12h16M4 18h16"/>,
  replay: <><path d="M3 10a9 9 0 1 1 1 7M3 4v6h6"/></>,
  arrow: <path d="M4 12h15m-6-6 6 6-6 6"/>,
  braces: <><path d="M9 4H8a2 2 0 0 0-2 2v3a3 3 0 0 1-3 3 3 3 0 0 1 3 3v3a2 2 0 0 0 2 2h1M15 4h1a2 2 0 0 1 2 2v3a3 3 0 0 0 3 3 3 3 0 0 0-3 3v3a2 2 0 0 1-2 2h-1"/></>,
  layers: <><path d="M4 6h16M4 12h16M4 18h12"/><path d="M6 4v4M6 10v4M6 16v4"/></>,
};

export function Icon({ name, size = 16 }: { name: string; size?: number }) {
  return <svg width={size} height={size} viewBox="0 0 24 24" fill="none" stroke="currentColor"
    strokeWidth="1.75" strokeLinecap="round" strokeLinejoin="round" aria-hidden="true">{shapes[name]}</svg>;
}
