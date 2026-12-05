import React, { useState } from 'react';
import { createPortfolio } from '../api';

export default function PortfolioAccounts({ market, accounts, selected, onSelect, onCreated, directoryError }) {
  const [creating, setCreating] = useState(false);
  const [saving, setSaving] = useState(false);
  const [error, setError] = useState(null);
  const account = accounts.find(row => row.id === selected);

  async function submit(event) {
    event.preventDefault();
    const fields = new FormData(event.currentTarget);
    const input = {
      id: fields.get('portfolioId').trim(),
      name: fields.get('managerName').trim(),
      strategy: fields.get('strategy').trim() || undefined,
    };
    setSaving(true);
    setError(null);
    try {
      const created = await createPortfolio(market, input);
      onCreated(created);
      setCreating(false);
    } catch (e) {
      setError(e.message);
    } finally {
      setSaving(false);
    }
  }

  return <div className="portfolio-account-panel">
    <div className="portfolio-account-toolbar">
      <label>Manager portfolio
        <select value={selected} onChange={(event) => onSelect(event.target.value)}>
          {accounts.map(row => <option key={row.id} value={row.id}>
            {row.name}{row.strategy ? ` · ${row.strategy}` : ''}
          </option>)}
        </select>
      </label>
      {!creating && <button type="button" className="secondary-button" onClick={() => setCreating(true)}>New portfolio</button>}
    </div>
    {account && selected !== 'default' && <p className="muted portfolio-account-id">Portfolio ID <code>{account.id}</code></p>}
    {directoryError && <p role="alert" className="muted">Could not list manager portfolios. {directoryError}</p>}
    {creating && <form className="portfolio-account-form" onSubmit={submit}>
      <label>Name<input name="managerName" required autoFocus maxLength={100} /></label>
      <label>Portfolio ID<input name="portfolioId" required maxLength={40} pattern="[a-z0-9][a-z0-9\-]{0,39}"
        placeholder="trend-following" title="Use lowercase letters, digits and hyphens." /></label>
      <label>Strategy <span>(optional)</span><input name="strategy" maxLength={300} /></label>
      <button className="secondary-button" disabled={saving}>{saving ? 'Creating…' : 'Create portfolio'}</button>
      <button type="button" className="secondary-button" disabled={saving} onClick={() => { setError(null); setCreating(false); }}>Cancel</button>
      {error && <p role="alert">{error}</p>}
    </form>}
  </div>;
}
