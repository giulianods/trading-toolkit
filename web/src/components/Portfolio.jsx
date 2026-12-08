import React, { useEffect, useId, useState } from 'react';
import { fetchPortfolio, fetchPortfolioBenchmark, fetchPortfolios } from '../api';
import EquityChart from './EquityChart';
import TradeHistory, { TradeFills } from './TradeHistory';
import PortfolioAccounts from './PortfolioAccounts';

const number = (v) => Number(v).toLocaleString(undefined, { maximumFractionDigits: 8 });
const pnlClass = (v) => Number(v) >= 0 ? 'pnl-positive' : 'pnl-negative';
const metric = (v, suffix = '') => v == null ? '—' : `${Number(v).toFixed(2)}${suffix}`;

function Performance({ stats }) {
  const [activeHelp, setActiveHelp] = useState(null);
  const helpId = useId();
  const metrics = [
    ['Sharpe ratio', metric(stats.sharpeRatio), 'Assumes a 0% risk-free rate and uses calendar-day returns.'],
    ['Annualized volatility', metric(stats.annualizedVolatilityPercent, '%'), 'Uses calendar-day returns and a 365.25-day year.'],
    ['Max drawdown', metric(stats.maxDrawdownPercent, '%')], ['Win/loss ratio', metric(stats.winLossRatio)],
    ['Win rate', metric(stats.winRatePercent, '%')], ['Profit factor', metric(stats.profitFactor)],
  ];
  return <section className="panel"><div className="panel-heading"><h2>Performance statistics</h2><span>Since inception</span></div>
    <dl className="performance-metrics">{metrics.map(([label, value, help]) => <div key={label}>
      <dt>{label}{help && <button type="button" className="metric-help" aria-label={`About ${label}`} title={help}
        aria-expanded={activeHelp === label} aria-controls={activeHelp === label ? helpId : undefined}
        onClick={() => setActiveHelp(current => current === label ? null : label)}>?</button>}</dt>
      <dd>{value}{activeHelp === label && <small className="metric-help-text" id={helpId}>{help}</small>}</dd>
    </div>)}</dl>
    <p className="performance-detail muted">{stats.winningExits} winning · {stats.losingExits} losing · {stats.flatExits} breakeven sell fills. Each partial sale counts as one exit after fees.</p>
  </section>;
}

export default function Portfolio({ market }) {
  const [accounts, setAccounts] = useState([{ id: 'default', name: 'Default portfolio' }]);
  const [selected, setSelected] = useState('default');
  const [directoryError, setDirectoryError] = useState(null);
  const [benchmark, setBenchmark] = useState(null);
  const [refresh, setRefresh] = useState(0);
  useEffect(() => {
    const controller = new AbortController();
    setDirectoryError(null);
    fetchPortfolios(market, controller.signal).then(result => {
      if (!controller.signal.aborted) setAccounts(result);
    }).catch(e => { if (!controller.signal.aborted) setDirectoryError(e.message); });
    return () => controller.abort();
  }, [market, refresh]);

  useEffect(() => {
    const controller = new AbortController();
    fetchPortfolioBenchmark(market, controller.signal).then(result => {
      if (!controller.signal.aborted) setBenchmark(result);
    }).catch(() => {
      if (!controller.signal.aborted) setBenchmark(null);
    });
    return () => controller.abort();
  }, [market, refresh]);

  function showCreated(account) {
    setAccounts(rows => rows.some(row => row.id === account.id) ? rows : [...rows, account]);
    setSelected(account.id);
    setRefresh(v => v + 1);
  }

  return <section className="workspace-section">
    <div className="section-title"><div><h1>Portfolio</h1><p>{market.label} · Cash account</p></div><button className="secondary-button" onClick={() => setRefresh(v => v + 1)}>Refresh portfolio</button></div>
    <PortfolioAccounts market={market} accounts={accounts} selected={selected} onSelect={setSelected}
      onCreated={showCreated} directoryError={directoryError} />
    <PortfolioDashboard key={selected} market={market} portfolioId={selected} refresh={refresh} benchmark={benchmark} />
  </section>;
}

function PortfolioDashboard({ market, portfolioId, refresh, benchmark }) {
  const [data, setData] = useState(null);
  const [error, setError] = useState(null);
  useEffect(() => {
    const controller = new AbortController();
    setData(null); setError(null);
    fetchPortfolio(market, controller.signal, portfolioId).then(result => {
      if (!controller.signal.aborted) setData(result);
    }).catch((e) => { if (!controller.signal.aborted) setError(e.message); });
    return () => controller.abort();
  }, [market, portfolioId, refresh]);
  const money = (v) => Number(v).toLocaleString(undefined, { style: 'currency', currency: data?.currency || 'USD' });
  return error ? <div className="section-empty" role="alert">{error}</div> : !data ? <div className="section-empty" role="status">Loading portfolio…</div> : <>
      <div className="portfolio-summary">
        <div className="equity-summary"><span>Portfolio value</span><strong>{money(data.equity)}</strong><small className={pnlClass(data.totalPnl)}>{money(data.totalPnl)} ({metric(data.returnPercent, '%')}) all time</small></div>
        {[['Cash / buying power', data.cash], ['Invested', data.marketValue], ['Realized P/L', data.realizedPnl], ['Unrealized P/L', data.unrealizedPnl]].map(([label, value]) => <div key={label}><span>{label}</span><strong className={label.includes('P/L') ? pnlClass(value) : ''}>{money(value)}</strong></div>)}
      </div>
      <EquityChart history={data.history} money={money} benchmark={benchmark} />
      {data.performance && <Performance stats={data.performance} />}
      <div className="panel"><div className="panel-heading"><h2>Positions</h2><span>{data.positions.length} holdings</span></div>
        {!data.positions.length ? <p className="section-empty">No open positions. Starting capital: {money(data.initialCapital)}.</p> : <div className="table-scroll"><table><thead><tr>{['Symbol', 'Quantity', 'Avg. entry', 'Last price', 'Market value', 'Unrealized P/L', 'Price as of'].map((h) => <th key={h}>{h}</th>)}</tr></thead><tbody>
          {data.positions.map((p) => <tr key={p.ticker}><th>{p.ticker}</th><td>{number(p.quantity)}</td><td>{money(p.averageEntryPrice)}</td><td>{money(p.currentPrice)}</td><td>{money(p.marketValue)}</td><td className={pnlClass(p.unrealizedPnl)}>{money(p.unrealizedPnl)}</td><td>{p.priceSource === 'last_fill' ? 'Last fill (no close available)' : p.quoteDate}</td></tr>)}
        </tbody></table></div>}
      </div>
      {data.tradeHistory && <TradeHistory market={market} groups={data.tradeHistory} trades={data.trades}
        currency={data.currency} money={money} number={number} />}
      <div className="panel"><div className="panel-heading"><h2>Activity</h2><span>{data.trades.length} recorded fills</span></div>
        {!data.trades.length ? <p className="section-empty">Buy and sell records submitted by your agent will appear here.</p>
          : <TradeFills fills={data.trades} money={money} number={number} label="Activity" />}
      </div>
      {!!data.cashEntries?.length && <div className="panel"><div className="panel-heading"><h2>Cash activity</h2></div>
        <div className="table-scroll"><table><thead><tr>{['Executed', 'Type', 'Amount', 'Notes'].map((h) => <th key={h}>{h}</th>)}</tr></thead><tbody>
          {data.cashEntries.map((c) => <tr key={c.id}><td>{new Date(c.executedAt).toLocaleString()}</td><th>{c.kind}</th><td>{money(['fee', 'withdrawal'].includes(c.kind) ? -c.amount : c.amount)}</td><td className="trade-notes">{c.notes || '—'}</td></tr>)}
        </tbody></table></div></div>}
      <p className="muted portfolio-note">Positions use stored daily closes or the last fill price. Cost basis includes buy fees.</p>
    </>;
}
