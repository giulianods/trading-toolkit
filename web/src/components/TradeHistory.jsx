import React, { useId, useMemo, useState } from 'react';
import TradePriceChart from './TradePriceChart';

export function TradeFills({ fills, money, number, label }) {
  return <div className="table-scroll"><table aria-label={label}>
    <thead><tr>{['Executed', 'Side', 'Symbol', 'Quantity', 'Fill price', 'Fees', 'Notes'].map((h) => <th key={h} scope="col">{h}</th>)}</tr></thead>
    <tbody>{fills.map((t) => <tr key={t.id}>
      <td><time dateTime={t.executedAt}>{new Date(t.executedAt).toLocaleString()}</time></td>
      <td><span className={`trade-side trade-side-${t.side}`}>{t.side}</span></td>
      <th scope="row">{t.ticker}</th><td>{number(t.quantity)}</td><td>{money(t.price)}</td><td>{money(t.fees)}</td>
      <td className="trade-notes">{t.notes || '—'}</td>
    </tr>)}</tbody>
  </table></div>;
}

function TradeDate({ at }) {
  return <time dateTime={at} title={new Date(at).toLocaleString()}>{new Date(at).toLocaleDateString()}</time>;
}

function TradeGroupRow({ market, group, fills, currency, money, number }) {
  const [expanded, setExpanded] = useState(false);
  const detail = useId();
  const matched = useMemo(() => group.fillIds.map(id => fills.get(id)).filter(Boolean), [group.fillIds, fills]);
  return <>
    <tr>
      <th scope="row"><button type="button" className="trade-group-toggle" aria-expanded={expanded}
        aria-controls={expanded ? detail : undefined} onClick={() => setExpanded(!expanded)}>
        <span aria-hidden="true">{expanded ? '▾' : '▸'}</span> {group.ticker}
      </button></th>
      <td><TradeDate at={group.openedAt} /></td><td><TradeDate at={group.closedAt} /></td>
      <td>{number(group.soldQuantity)}</td>
      <td>{money(group.buyCost)}</td><td>{money(group.sellProceeds)}</td>
      <td className={group.realizedPnl > 0 ? 'pnl-positive' : group.realizedPnl < 0 ? 'pnl-negative' : undefined}>
        {money(group.realizedPnl)}
      </td>
    </tr>
    {expanded && <tr className="trade-group-detail" id={detail}><td colSpan={7}>
      <div className="trade-group-content">
        {matched.length > 0 && <TradePriceChart market={market} ticker={group.ticker} fills={matched} currency={currency} />}
        <TradeFills fills={matched} money={money} number={number}
          label={`${group.ticker} fills for position opened ${new Date(group.openedAt).toLocaleString()}`} />
      </div>
    </td></tr>}
  </>;
}

export default function TradeHistory({ market, groups, trades, currency, money, number }) {
  const fills = useMemo(() => new Map(trades.map(t => [t.id, t])), [trades]);
  const closed = groups.filter(group => group.closedAt);
  return <section className="panel">
    <div className="panel-heading"><h2>Trade history</h2><span>{closed.length} closed</span></div>
    {!closed.length ? <p className="section-empty">No closed trades yet.</p> : <>
      <div className="table-scroll trade-history-scroll"><table aria-label="Trade history">
        <thead><tr>{['Symbol', 'Opened', 'Closed', 'Shares', 'Buy cost', 'Net proceeds', 'Realized P/L'].map(h => <th key={h} scope="col">{h}</th>)}</tr></thead>
        <tbody>{closed.map(group => <TradeGroupRow market={market} group={group} fills={fills} currency={currency} money={money} number={number}
          key={group.fillIds[0]} />)}</tbody>
      </table></div>
    </>}
  </section>;
}
