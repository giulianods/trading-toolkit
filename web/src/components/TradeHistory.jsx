import React, { useId, useMemo, useState } from 'react';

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

function TradeGroupRow({ group, fills, money, number }) {
  const [expanded, setExpanded] = useState(false);
  const detail = useId();
  const status = group.closedAt ? 'Closed' : group.soldQuantity > 0 ? 'Partial exit' : 'Open';
  return <>
    <tr>
      <th scope="row"><button type="button" className="trade-group-toggle" aria-expanded={expanded}
        aria-controls={expanded ? detail : undefined} onClick={() => setExpanded(!expanded)}>
        <span aria-hidden="true">{expanded ? '▾' : '▸'}</span> {group.ticker}
      </button></th>
      <td>{status}</td><td><TradeDate at={group.openedAt} /></td>
      <td>{group.closedAt ? <TradeDate at={group.closedAt} /> : '—'}</td>
      <td>{number(group.boughtQuantity)}</td><td>{number(group.soldQuantity)}</td><td>{number(group.remainingQuantity)}</td>
      <td>{money(group.buyCost)}</td><td>{group.soldQuantity > 0 ? money(group.sellProceeds) : '—'}</td>
      <td className={group.realizedPnl > 0 ? 'pnl-positive' : group.realizedPnl < 0 ? 'pnl-negative' : undefined}>
        {group.soldQuantity > 0 ? money(group.realizedPnl) : '—'}
      </td>
    </tr>
    {expanded && <tr className="trade-group-detail" id={detail}><td colSpan={10}>
      <TradeFills fills={group.fillIds.map(id => fills.get(id))} money={money} number={number}
        label={`${group.ticker} fills for position opened ${new Date(group.openedAt).toLocaleString()}`} />
    </td></tr>}
  </>;
}

export default function TradeHistory({ groups, trades, money, number }) {
  const fills = useMemo(() => new Map(trades.map(t => [t.id, t])), [trades]);
  return <section className="panel">
    <div className="panel-heading"><h2>Trade history</h2><span>{groups.filter(g => g.closedAt).length} closed · {groups.filter(g => !g.closedAt).length} open</span></div>
    {!groups.length ? <p className="section-empty">Trade history starts with your first buy.</p> : <>
      <p className="performance-detail muted">Each row follows one position from its first buy until all shares are sold. Expand a symbol to see its fills. Costs, proceeds, and realized P/L reflect fees and average-cost accounting.</p>
      <div className="table-scroll"><table aria-label="Trade history">
        <thead><tr>{['Symbol', 'Status', 'Opened', 'Closed', 'Bought', 'Sold', 'Remaining', 'Buy cost', 'Net proceeds', 'Realized P/L'].map(h => <th key={h} scope="col">{h}</th>)}</tr></thead>
        <tbody>{groups.map(group => <TradeGroupRow group={group} fills={fills} money={money} number={number}
          key={group.fillIds[0]} />)}</tbody>
      </table></div>
    </>}
  </section>;
}
