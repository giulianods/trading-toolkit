import React, { useEffect, useState } from 'react';
import { fetchPortfolio, savePortfolioOpening } from '../api';
import EquityChart from './EquityChart';
import TradeHistory, { TradeFills } from './TradeHistory';

const number = (v) => Number(v).toLocaleString(undefined, { maximumFractionDigits: 8 });
const pnlClass = (v) => Number(v) >= 0 ? 'pnl-positive' : 'pnl-negative';
const metric = (v, suffix = '') => v == null ? '—' : `${Number(v).toFixed(2)}${suffix}`;

function OpeningBalance({ market, data, money, onSave }) {
  const [editing, setEditing] = useState(false);
  const initialCapital = data.initialCapitalDecimal ?? String(data.initialCapital);
  const [capital, setCapital] = useState(initialCapital);
  const initialTime = data.inceptionAt?.slice(0, 19) || '';
  const [inception, setInception] = useState(initialTime);
  const [saving, setSaving] = useState(false);
  const [error, setError] = useState('');
  async function submit(event) {
    event.preventDefault();
    setSaving(true);
    setError('');
    try {
      const timestamp = inception === initialTime && data.inceptionAt ? data.inceptionAt : new Date(`${inception}Z`).toISOString();
      await savePortfolioOpening(market, data.version, capital.trim(), timestamp);
      onSave();
    } catch (e) {
      setError(e.message);
      setSaving(false);
    }
  }
  return <section className="panel"><div className="panel-heading">
    <div><h2>Opening balance</h2><p className="muted">{money(data.initialCapital)} · {data.inceptionAt ? new Date(data.inceptionAt).toLocaleString() : 'Inception time unset'}</p></div>
    {!editing && <button className="secondary-button" onClick={() => setEditing(true)}>Edit opening balance</button>}
  </div>{editing && <form className="opening-form" onSubmit={submit}>
    <label>Starting capital ({data.currency})<input required inputMode="decimal" value={capital} onChange={(e) => setCapital(e.target.value)} /></label>
    <label>Inception time (UTC)<input type="datetime-local" step="1" required value={inception} onChange={(e) => setInception(e.target.value)} /></label>
    <button className="secondary-button" disabled={saving}>{saving ? 'Saving…' : 'Save opening balance'}</button>
    <button type="button" className="secondary-button" disabled={saving} onClick={() => { setCapital(initialCapital); setInception(initialTime); setError(''); setEditing(false); }}>Cancel</button>
    {error && <p role="alert">{error}</p>}
  </form>}</section>;
}

function Performance({ stats }) {
  const metrics = [
    ['Sharpe ratio', metric(stats.sharpeRatio)], ['Annualized volatility', metric(stats.annualizedVolatilityPercent, '%')],
    ['Max drawdown', metric(stats.maxDrawdownPercent, '%')], ['Win/loss ratio', metric(stats.winLossRatio)],
    ['Win rate', metric(stats.winRatePercent, '%')], ['Profit factor', metric(stats.profitFactor)],
  ];
  return <section className="panel"><div className="panel-heading"><h2>Performance statistics</h2><span>Since inception</span></div>
    <dl className="performance-metrics">{metrics.map(([label, value]) => <div key={label}><dt>{label}</dt><dd>{value}</dd></div>)}</dl>
    <p className="performance-detail muted">{stats.winningExits} winning · {stats.losingExits} losing · {stats.flatExits} breakeven sell fills. Each partial sale counts as one exit after fees.</p>
    <p className="performance-detail muted">Sharpe and volatility use calendar-day returns, carried-forward prices and a 365.25-day year. Sharpe assumes a 0% risk-free rate. Returns and drawdown adjust for deposits and withdrawals. A dash means the metric is undefined.</p>
  </section>;
}

export default function Portfolio({ market }) {
  const [data, setData] = useState(null);
  const [error, setError] = useState(null);
  const [refresh, setRefresh] = useState(0);
  useEffect(() => {
    const controller = new AbortController();
    setData(null); setError(null);
    fetchPortfolio(market, controller.signal).then(setData).catch((e) => { if (!controller.signal.aborted) setError(e.message); });
    return () => controller.abort();
  }, [market, refresh]);
  const money = (v) => Number(v).toLocaleString(undefined, { style: 'currency', currency: data?.currency || 'USD' });
  return <section className="workspace-section">
    <div className="section-title"><div><h1>Portfolio</h1><p>{market.label} · Cash account</p></div><button className="secondary-button" onClick={() => setRefresh((v) => v + 1)}>Refresh portfolio</button></div>
    {error ? <div className="section-empty" role="alert">{error}</div> : !data ? <div className="section-empty" role="status">Loading portfolio…</div> : <>
      <div className="portfolio-summary">
        <div className="equity-summary"><span>Portfolio value</span><strong>{money(data.equity)}</strong><small className={pnlClass(data.totalPnl)}>{money(data.totalPnl)} ({metric(data.returnPercent, '%')}) all time</small></div>
        {[['Cash / buying power', data.cash], ['Invested', data.marketValue], ['Realized P/L', data.realizedPnl], ['Unrealized P/L', data.unrealizedPnl]].map(([label, value]) => <div key={label}><span>{label}</span><strong className={label.includes('P/L') ? pnlClass(value) : ''}>{money(value)}</strong></div>)}
      </div>
      <EquityChart history={data.history} money={money} />
      {data.performance && <Performance stats={data.performance} />}
      <OpeningBalance data={data} market={market} money={money} onSave={() => setRefresh((v) => v + 1)} />
      <div className="panel"><div className="panel-heading"><h2>Positions</h2><span>{data.positions.length} holdings</span></div>
        {!data.positions.length ? <p className="section-empty">No open positions. Starting capital: {money(data.initialCapital)}.</p> : <div className="table-scroll"><table><thead><tr>{['Symbol', 'Quantity', 'Avg. entry', 'Last price', 'Market value', 'Unrealized P/L', 'Price as of'].map((h) => <th key={h}>{h}</th>)}</tr></thead><tbody>
          {data.positions.map((p) => <tr key={p.ticker}><th>{p.ticker}</th><td>{number(p.quantity)}</td><td>{money(p.averageEntryPrice)}</td><td>{money(p.currentPrice)}</td><td>{money(p.marketValue)}</td><td className={pnlClass(p.unrealizedPnl)}>{money(p.unrealizedPnl)}</td><td>{p.priceSource === 'last_fill' ? 'Last fill (no close available)' : p.quoteDate}</td></tr>)}
        </tbody></table></div>}
      </div>
      {data.tradeHistory && <TradeHistory groups={data.tradeHistory} trades={data.trades} money={money} number={number} />}
      <div className="panel"><div className="panel-heading"><h2>Activity</h2><span>{data.trades.length} recorded fills</span></div>
        {!data.trades.length ? <p className="section-empty">Buy and sell records submitted by your agent will appear here.</p>
          : <TradeFills fills={data.trades} money={money} number={number} label="Activity" />}
      </div>
      {!!data.cashEntries?.length && <div className="panel"><div className="panel-heading"><h2>Cash activity</h2></div>
        <div className="table-scroll"><table><thead><tr>{['Executed', 'Type', 'Amount', 'Notes'].map((h) => <th key={h}>{h}</th>)}</tr></thead><tbody>
          {data.cashEntries.map((c) => <tr key={c.id}><td>{new Date(c.executedAt).toLocaleString()}</td><th>{c.kind}</th><td>{money(['fee', 'withdrawal'].includes(c.kind) ? -c.amount : c.amount)}</td><td className="trade-notes">{c.notes || '—'}</td></tr>)}
        </tbody></table></div></div>}
      <p className="muted portfolio-note">Positions use stored daily closes or the last fill price. Cost basis includes buy fees.</p>
    </>}
  </section>;
}
