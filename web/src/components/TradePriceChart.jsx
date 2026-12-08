import React, { useEffect, useId, useMemo, useState } from 'react';
import { fetchQuoteHistory } from '../api';

const SESSIONS_BEFORE = 45;
const SESSIONS_AFTER = 30;
const RETURN_PCTS = [20, 15, 10, 5, -5, -10, -15];
const WIDTH = 1000;
const HEIGHT = 220;
const VOLUME_HEIGHT = 60;
const GUIDE_LABEL_GAP = 9;
const RAY_END_X = WIDTH - 40;
const CANDLE_AREA_END_X = RAY_END_X - 45;
const MIN_RAY_LENGTH = 100;
const marketZones = { ro: 'Europe/Bucharest', us: 'America/New_York', de: 'Europe/Berlin',
  jp: 'Asia/Tokyo', ca: 'America/Toronto' };
const axisDate = new Intl.DateTimeFormat(undefined, { month: 'short', day: 'numeric', timeZone: 'UTC' });
const axisDateWithYear = new Intl.DateTimeFormat(undefined, {
  month: 'short', day: 'numeric', year: '2-digit', timeZone: 'UTC',
});
const volumeNumber = new Intl.NumberFormat();
const compactVolume = new Intl.NumberFormat(undefined, { notation: 'compact', maximumFractionDigits: 1 });

function tradeChartData(quotes, fills, country) {
  const sessionDate = new Intl.DateTimeFormat('en', { timeZone: marketZones[country] || 'UTC',
    year: 'numeric', month: '2-digit', day: '2-digit' });
  const marks = new Map();
  let sharesBought = 0;
  let purchaseValue = 0;
  for (const fill of fills) {
    const parts = Object.fromEntries(sessionDate.formatToParts(new Date(fill.executedAt)).map(({ type, value }) => [type, value]));
    const day = `${parts.year}-${parts.month}-${parts.day}`;
    const price = Number(fill.price);
    if (fill.side === 'buy') {
      const quantity = Number(fill.quantity);
      sharesBought += quantity;
      purchaseValue += quantity * price;
    }
    const key = `${day}:${price}`;
    if (!marks.has(key)) marks.set(key, { key, day, price, fills: [] });
    marks.get(key).fills.push(fill);
  }
  const points = [...marks.values()];
  const fillDays = [...new Set(points.map(p => p.day))].sort();
  const quotesByDay = quotes
    .map(q => ({ day: q.day, open: Number(q.o), high: Number(q.h), low: Number(q.l), close: Number(q.c), volume: Number(q.v ?? NaN) }))
    .filter(q => [q.open, q.high, q.low, q.close].every(p => Number.isFinite(p) && p > 0))
    .sort((a, b) => a.day.localeCompare(b.day));
  const candles = [
    ...quotesByDay.filter(q => q.day < fillDays[0]).slice(-SESSIONS_BEFORE),
    ...quotesByDay.filter(q => q.day >= fillDays[0] && q.day <= fillDays.at(-1)),
    ...quotesByDay.filter(q => q.day > fillDays.at(-1)).slice(0, SESSIONS_AFTER),
  ];
  // Give an execution its own slot when there is no stored candle for that date.
  const sessions = [...new Set([...fillDays, ...candles.map(q => q.day)])].sort();
  const lastFillSlot = sessions.indexOf(fillDays.at(-1)) + 0.5;
  const slot = Math.min(CANDLE_AREA_END_X / sessions.length, (RAY_END_X - MIN_RAY_LENGTH) / lastFillSlot);
  const positions = new Map(sessions.map((day, i) => [day, (i + 0.5) * slot]));
  const fillPrices = points.map(p => p.price);
  const averageBuyPrice = sharesBought > 0 ? purchaseValue / sharesBought : 0;
  const observedHigh = Math.max(...fillPrices, ...candles.map(q => q.high));
  const guides = [];
  if (averageBuyPrice > 0) {
    const maxGain = Math.floor((observedHigh / averageBuyPrice - 1) * 100 + 1e-8);
    // Keep higher guides in multiples of five and cap the number of extra lines.
    const extraStep = Math.max(5, Math.ceil((maxGain - 20) / 30) * 5);
    const guidePercents = [...RETURN_PCTS];
    for (let percent = 20 + extraStep; percent <= maxGain; percent += extraStep) guidePercents.unshift(percent);
    guides.push(...guidePercents.map(percent => ({ percent, price: averageBuyPrice * (100 + percent) / 100 })));
  }
  const min = Math.min(...fillPrices, ...candles.map(q => q.low), ...guides.map(guide => guide.price));
  const max = Math.max(observedHigh, ...guides.map(guide => guide.price));
  const pad = (max - min) * 0.08 || max * 0.01;
  const low = Math.max(0, min - pad);
  const high = max + pad;
  const priceY = price => (high - price) / (high - low) * HEIGHT;
  const priceAt = fraction => high - fraction * (high - low);
  // Keep the labels distinct on narrow screens while leaving the lines at their exact prices.
  let nextLabelY = GUIDE_LABEL_GAP / 2;
  const positionedGuides = guides.map((guide, i) => {
    const y = priceY(guide.price);
    const lastLabelY = HEIGHT - GUIDE_LABEL_GAP * (guides.length - i - 0.5);
    const labelY = Math.max(nextLabelY, Math.min(lastLabelY, y));
    nextLabelY = labelY + GUIDE_LABEL_GAP;
    return { ...guide, y, labelY, tone: guide.percent > 0 ? 'trade-return-gain' : 'trade-return-loss' };
  });
  const dateCount = Math.min(4, sessions.length);
  const dates = Array.from({ length: dateCount }, (_, i) => {
    const day = sessions[dateCount === 1 ? 0 : Math.round((sessions.length - 1) * i / (dateCount - 1))];
    return { day, x: positions.get(day) };
  });
  const fillMarks = points.map(mark => ({ ...mark, x: positions.get(mark.day), y: priceY(mark.price) }));
  // Fills arrive in the ledger's replay order, including fills within the same session.
  const firstFill = fills[0];
  const lastFill = fills.at(-1);
  const rays = [
    { type: 'entry', label: 'Entry', fill: firstFill, side: 'buy' },
    { type: 'exit', label: 'Exit', fill: lastFill, side: 'sell' },
  ].filter(({ fill, side }) => fill.side === side).map(({ type, label, fill }) => ({
    ...fillMarks.find(mark => mark.fills.includes(fill)), type, label,
  }));
  const volumeCandles = candles.filter(q => Number.isFinite(q.volume) && q.volume >= 0);
  const volumeTop = Math.ceil(Math.max(0, ...volumeCandles.map(q => q.volume)) * 1.1);
  const volumeY = volume => (1 - volume / (volumeTop || 1)) * VOLUME_HEIGHT;
  return { marks: fillMarks, rays, sessions, slot,
    candles, candleWidth: Math.min(12, slot * 0.7), positions, dates, priceY, priceAt,
    volumeCandles, volumeTop, volumeY,
    averageBuyPrice, guides: positionedGuides,
    levels: Array.from({ length: 5 }, (_, i) => high - (high - low) * i / 4) };
}

export default function TradePriceChart({ market, ticker, fills, currency }) {
  const [quotes, setQuotes] = useState([]);
  const [loading, setLoading] = useState(true);
  const [active, setActive] = useState(null);
  const [cursor, setCursor] = useState(null);
  const readoutId = useId();
  useEffect(() => {
    const controller = new AbortController();
    fetchQuoteHistory(market, ticker, controller.signal).then(result => {
      if (!controller.signal.aborted) setQuotes(result);
    }).catch(() => {
      if (!controller.signal.aborted) setQuotes([]);
    }).finally(() => {
      if (!controller.signal.aborted) setLoading(false);
    });
    return () => controller.abort();
  }, [market, ticker]);
  const chart = useMemo(() => tradeChartData(quotes, fills, market.country), [quotes, fills, market.country]);
  const axisMoney = useMemo(() => new Intl.NumberFormat(undefined, { style: 'currency', currency, maximumFractionDigits: 6 }), [currency]);
  const fillMoney = useMemo(() => new Intl.NumberFormat(undefined, { style: 'currency', currency, maximumFractionDigits: 8 }), [currency]);
  const style = point => ({ left: `${point.x / WIDTH * 100}%`, top: `${point.y / HEIGHT * 100}%` });
  const describe = mark => mark.fills.map(fill => {
    const side = fill.side === 'buy' ? 'Buy' : 'Sell';
    return `${side} ${fill.quantity} at ${fillMoney.format(fill.price)} on ${mark.day}`;
  }).join(' · ');
  const selected = chart.marks.find(mark => mark.key === active);
  const dateFormat = chart.dates[0].day.slice(0, 4) === chart.dates.at(-1).day.slice(0, 4) ? axisDate : axisDateWithYear;
  const bar = chart.candles.find(candle => candle.day === cursor?.day);
  const cursorX = cursor && chart.positions.get(cursor.day);
  const cursorVolume = Number.isFinite(bar?.volume) && bar.volume >= 0 ? bar.volume : null;
  const cursorPrice = !cursor || cursor.panel === 'volume' ? null : cursor.fraction === null
    ? bar?.close ?? chart.marks.find(mark => mark.day === cursor.day)?.price
    : chart.priceAt(cursor.fraction);
  const cursorPriceY = cursorPrice != null ? chart.priceY(cursorPrice) : null;
  const cursorVolumeY = cursor?.panel === 'volume' && cursorVolume !== null ? chart.volumeY(cursorVolume) : null;

  function move(event, panel) {
    const { left, top, width, height } = event.currentTarget.getBoundingClientRect();
    if (!width || !height) return;
    const index = Math.floor((event.clientX - left) / width * WIDTH / chart.slot);
    const day = chart.sessions[Math.max(0, Math.min(chart.sessions.length - 1, index))];
    const fraction = panel === 'price' ? Math.max(0, Math.min(1, (event.clientY - top) / height)) : null;
    setCursor(previous => previous?.day === day && previous.panel === panel && previous.fraction === fraction
      ? previous : { day, panel, fraction });
  }

  function navigate(event) {
    if (event.target !== event.currentTarget) return;
    const last = chart.sessions.length - 1;
    const index = cursor ? chart.sessions.indexOf(cursor.day) : last;
    const next = {
      ArrowLeft: Math.max(0, index - 1), ArrowRight: Math.min(last, index + 1), Home: 0, End: last, Escape: null,
    };
    if (Object.hasOwn(next, event.key)) {
      event.preventDefault();
      const step = next[event.key];
      setCursor(step === null ? null : { day: chart.sessions[step], panel: 'price', fraction: null });
    }
  }

  const candleShapes = useMemo(() => chart.candles.map(({ day, open, high, low, close }) => {
    const x = chart.positions.get(day);
    const openY = chart.priceY(open);
    const closeY = chart.priceY(close);
    return <g key={day} className={`trade-candle ${close >= open ? 'trade-candle-up' : 'trade-candle-down'}`}>
      <title>{`${day} · Open ${axisMoney.format(open)} · High ${axisMoney.format(high)} · Low ${axisMoney.format(low)} · Close ${axisMoney.format(close)}`}</title>
      <line x1={x} x2={x} y1={chart.priceY(high)} y2={chart.priceY(low)} />
      <rect x={x - chart.candleWidth / 2} width={chart.candleWidth}
        y={Math.min(openY, closeY)} height={Math.max(1, Math.abs(openY - closeY))} />
    </g>;
  }), [chart, axisMoney]);
  const volumeBars = useMemo(() => chart.volumeCandles.map(({ day, open, close, volume }) => {
    const y = chart.volumeY(volume);
    return <rect key={day} className={`trade-volume-bar ${close >= open ? 'trade-candle-up' : 'trade-candle-down'}`}
      x={chart.positions.get(day) - chart.candleWidth / 2} width={chart.candleWidth} y={y} height={VOLUME_HEIGHT - y} />;
  }), [chart]);

  return <figure className="trade-price-chart" aria-label={`${ticker} price chart with buy and sell fills`}>
    <figcaption className="trade-chart-key">
      {chart.candles.length > 0 && <strong>Daily candlesticks</strong>}
      <span><b className="pnl-positive" aria-hidden="true">▲</b> Buy</span>
      <span><b className="pnl-negative" aria-hidden="true">▼</b> Sell</span>
      {chart.averageBuyPrice > 0 && <span>Avg. buy <strong>{axisMoney.format(chart.averageBuyPrice)}</strong></span>}
      {chart.rays.map(({ type, label, price, day }) => <span key={type}
        className={`trade-ray-key trade-ray-${type}`} title={`${fillMoney.format(price)} on ${day}`}>{label}</span>)}
    </figcaption>
    <div className="equity-plot-layout trade-chart-layout">
      <div className="trade-price-plot" role="group" tabIndex={0}
        aria-label="Trade price chart. Use the arrow keys to explore sessions." aria-describedby={readoutId}
        onPointerMove={event => move(event, 'price')} onPointerDown={event => move(event, 'price')}
        onPointerLeave={() => setCursor(null)} onPointerCancel={() => setCursor(null)} onKeyDown={navigate}
        onFocus={event => {
          if (event.target === event.currentTarget) {
            setCursor(previous => previous ?? { day: chart.sessions.at(-1), panel: 'price', fraction: null });
          }
        }} onBlur={event => { if (event.target === event.currentTarget) setCursor(null); }}>
        <svg viewBox={`0 0 ${WIDTH} ${HEIGHT}`} preserveAspectRatio="none" aria-hidden="true">
          {chart.levels.map((_, i) => <line key={i} x2={WIDTH} y1={i * HEIGHT / 4} y2={i * HEIGHT / 4} className="equity-gridline" />)}
          {chart.dates.map(p => <line key={p.day} x1={p.x} x2={p.x} y2={HEIGHT} className="equity-gridline" />)}
          {chart.guides.map(({ percent, y, tone }) => <line key={percent}
            className={`trade-return-guide ${tone}`} x2={WIDTH} y1={y} y2={y} />)}
          {chart.rays.map(({ type, x, y }) => <line key={type}
            className={`trade-execution-ray trade-ray-${type}`} x1={x} x2={RAY_END_X} y1={y} y2={y} />)}
          {candleShapes}
          {cursorX != null && <line className="equity-crosshair trade-crosshair" x1={cursorX} x2={cursorX} y2={HEIGHT} />}
          {cursorPriceY != null && <line className="equity-crosshair trade-crosshair" x2={WIDTH} y1={cursorPriceY} y2={cursorPriceY} />}
        </svg>
        {chart.marks.map(mark => <button key={mark.key} type="button" className="trade-chart-marker" style={style(mark)}
          aria-label={describe(mark)} onMouseEnter={() => setActive(mark.key)} onMouseLeave={() => setActive(null)}
          onFocus={() => setActive(mark.key)} onBlur={() => setActive(null)} onClick={() => setActive(mark.key)}>
          {mark.fills.some(f => f.side === 'buy') && <span aria-hidden="true" className="pnl-positive">▲</span>}
          {mark.fills.some(f => f.side === 'sell') && <span aria-hidden="true" className="pnl-negative">▼</span>}
        </button>)}
      </div>
      <div className="trade-price-axis">
        {chart.guides.length > 0 && <div className="trade-return-axis" role="group" aria-label="Price change from average buy">
          <svg className="trade-return-leaders" viewBox={`0 0 10 ${HEIGHT}`} preserveAspectRatio="none" aria-hidden="true">
            {chart.guides.map(({ percent, y, labelY, tone }) => labelY !== y &&
              <line key={percent} className={tone} x2="10" y1={y} y2={labelY} />)}
          </svg>
          {chart.guides.map(({ percent, price, labelY, tone }) => <span key={percent}
            className={tone} style={{ top: `${labelY / HEIGHT * 100}%` }} title={fillMoney.format(price)}>
            {percent > 0 ? '+' : '−'}{Math.abs(percent)}%
          </span>)}
        </div>}
        <div className="equity-y-axis" aria-hidden="true">
          {chart.levels.map((price, i) => <span className="equity-y-tick" key={i}>{axisMoney.format(price)}</span>)}
          {cursorPriceY != null && <span className="equity-axis-label equity-axis-value trade-crosshair-label"
            style={{ top: `${cursorPriceY / HEIGHT * 100}%` }}>{axisMoney.format(cursorPrice)}</span>}
        </div>
      </div>
      {volumeBars.length > 0 && <>
        <div className="trade-volume-plot" aria-hidden="true"
          onPointerMove={event => move(event, 'volume')} onPointerDown={event => move(event, 'volume')}
          onPointerLeave={() => setCursor(null)} onPointerCancel={() => setCursor(null)}>
          <svg viewBox={`0 0 ${WIDTH} ${VOLUME_HEIGHT}`} preserveAspectRatio="none">
            {[0, VOLUME_HEIGHT].map(y => <line key={y} x2={WIDTH} y1={y} y2={y} className="equity-gridline" />)}
            {chart.dates.map(p => <line key={p.day} x1={p.x} x2={p.x} y2={VOLUME_HEIGHT} className="equity-gridline" />)}
            {volumeBars}
            {cursorX != null && <line className="equity-crosshair trade-crosshair" x1={cursorX} x2={cursorX} y2={VOLUME_HEIGHT} />}
            {cursorVolumeY != null && <line className="equity-crosshair trade-crosshair" x2={WIDTH} y1={cursorVolumeY} y2={cursorVolumeY} />}
          </svg>
        </div>
        <div className="trade-volume-axis">
          <span>Volume</span>
          <span aria-hidden="true">{compactVolume.format(chart.volumeTop)}</span>
          {cursorVolumeY != null && <span className="equity-axis-label equity-axis-value trade-crosshair-label" aria-hidden="true"
            style={{ top: `${cursorVolumeY / VOLUME_HEIGHT * 100}%` }}>{volumeNumber.format(cursorVolume)}</span>}
        </div>
      </>}
      <div className="equity-x-axis" aria-hidden="true">
        {chart.dates.map(p => <span key={p.day} style={{ left: `${p.x / WIDTH * 100}%` }}>{dateFormat.format(new Date(p.day))}</span>)}
        {cursorX != null && <time className="equity-axis-label equity-axis-date trade-crosshair-label" dateTime={cursor.day}
          style={{ '--crosshair-x': `${cursorX / WIDTH * 100}%` }}>{cursor.day}</time>}
      </div>
    </div>
    <p className="trade-chart-readout muted" id={readoutId} aria-live="polite">
      {selected ? describe(selected) : cursor ? <>
        <time dateTime={cursor.day}>{cursor.day}</time>
        {bar ? ` · Open ${axisMoney.format(bar.open)} · High ${axisMoney.format(bar.high)} · Low ${axisMoney.format(bar.low)} · Close ${axisMoney.format(bar.close)}`
          : ' · No stored daily prices for this session.'}
        {cursorVolume !== null && ` · Volume ${volumeNumber.format(cursorVolume)}`}
      </> : loading ? 'Loading daily prices…' : !chart.candles.length ? 'No stored daily prices for this trade.' : ''}
    </p>
  </figure>;
}
