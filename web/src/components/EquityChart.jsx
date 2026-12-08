import React, { useId, useMemo, useState } from 'react';

const DAY = 86400000;
const WIDTH = 1000;
const HEIGHT = 260;
const ranges = { '1M': 30, '3M': 90, '1Y': 365, ALL: Infinity };
const axisDate = new Intl.DateTimeFormat(undefined, { month: 'short', day: 'numeric', timeZone: 'UTC' });

function nearestPoint(points, x) {
  let low = 0;
  let high = points.length - 1;
  while (low < high) {
    const mid = Math.floor((low + high) / 2);
    if (points[mid].x + points[mid + 1].x < 2 * x) low = mid + 1;
    else high = mid;
  }
  return low;
}

function rebasedBenchmark(equity, bars) {
  let mark = 0;
  let anchor;
  return bars.filter(bar => bar.day >= equity[0].date && bar.day <= equity.at(-1).date && Number(bar.close) > 0)
    .flatMap(bar => {
      while (mark + 1 < equity.length && equity[mark + 1].date <= bar.day) mark += 1;
      if (!anchor && Number(equity[mark].equity) > 0) anchor = { equity: Number(equity[mark].equity), close: Number(bar.close) };
      return anchor ? [{ date: bar.day, equity: anchor.equity * (Number(bar.close) / anchor.close) }] : [];
    });
}

function chartData(history, range, benchmark) {
  if (!history.length) return { points: [], ticks: [] };
  const end = Date.parse(history.at(-1).date);
  const visible = history.filter(({ date }) => Date.parse(date) >= end - ranges[range] * DAY);
  const start = Date.parse(visible[0].date);
  const index = rebasedBenchmark(visible, benchmark?.bars || []);
  const comparison = index.length > 1 ? index : [];
  const { min, max } = visible.concat(comparison).reduce(({ min, max }, { equity }) => ({
    min: Math.min(min, equity), max: Math.max(max, equity),
  }), { min: Infinity, max: -Infinity });
  const padding = (max - min) * 0.1 || Math.max(Math.abs(max) * 0.01, 1);
  const bottom = Math.max(0, min - padding);
  const top = max + padding;
  const project = ({ date, equity }) => ({
    date, equity,
    x: start === end ? WIDTH / 2 : (Date.parse(date) - start) / (end - start) * WIDTH,
    y: (top - Number(equity)) / (top - bottom) * HEIGHT,
  });
  const points = visible.map(project);
  const indexLine = comparison.map(project).map(({ x, y }) => `${x},${y}`).join(' ');
  const count = Math.min(5, Math.floor((end - start) / DAY) + 1);
  const ticks = Array.from({ length: count }, (_, i) => {
    const day = count === 1 ? start : start + Math.round((end - start) / DAY * i / (count - 1)) * DAY;
    return { day, percent: count === 1 ? 50 : (day - start) / (end - start) * 100 };
  });
  const line = points.map(({ x, y }) => `${x},${y}`).join(' ');
  const area = `0,${HEIGHT} ${line} ${WIDTH},${HEIGHT}`;
  const levels = Array.from({ length: 5 }, (_, i) => top - (top - bottom) * i / 4);
  return { points, ticks, line, area, levels, indexLine };
}

export default function EquityChart({ history, money, benchmark }) {
  const [range, setRange] = useState('ALL');
  const [selection, select] = useState(null);
  const gradient = useId();
  const description = useId();
  const { points, ticks, line, area, levels, indexLine } = useMemo(
    () => chartData(history, range, benchmark), [history, range, benchmark]);
  const active = points[selection];
  const activeX = active && `${active.x / WIDTH * 100}%`;
  const activeY = active && `${active.y / HEIGHT * 100}%`;
  const last = points.at(-1);
  const readout = active || last;

  function move(event) {
    const { left, width } = event.currentTarget.getBoundingClientRect();
    if (width > 0) select(nearestPoint(points, (event.clientX - left) / width * WIDTH));
  }

  function navigate(event) {
    const index = selection ?? points.length - 1;
    const next = {
      ArrowLeft: Math.max(0, index - 1), ArrowRight: Math.min(points.length - 1, index + 1),
      Home: 0, End: points.length - 1, Escape: null,
    };
    if (Object.hasOwn(next, event.key)) {
      event.preventDefault();
      select(next[event.key]);
    }
  }

  return <section className="portfolio-chart panel">
    <div className="panel-heading">
      <h2>Equity history</h2>
      <div className="range-buttons" role="group" aria-label="Equity date range">
        {Object.keys(ranges).map((r) => <button key={r} aria-pressed={r === range} onClick={() => { setRange(r); select(null); }}>{r}</button>)}
      </div>
    </div>
    {!last ? <p className="muted">Equity history starts when an opening balance or activity is recorded.</p> : <>
      <div className="equity-readout" id={description} aria-live="polite">
        <time dateTime={readout.date}>{readout.date}</time><strong>{money(readout.equity)}</strong>
        {indexLine && <span className="equity-benchmark-key"
          title={`${benchmark.index.name}, rebased to portfolio equity at the first overlapping index close`}>
          {benchmark.index.symbol} · rebased
        </span>}
      </div>
      <div className="equity-plot-layout">
        <div className="equity-plot" tabIndex={0} role="group" aria-label="Equity chart. Use the arrow keys to explore."
          aria-describedby={description} onPointerMove={move} onPointerDown={move} onPointerLeave={() => select(null)}
          onKeyDown={navigate} onFocus={() => select(i => i ?? points.length - 1)} onBlur={() => select(null)}>
          <svg viewBox={`0 0 ${WIDTH} ${HEIGHT}`} preserveAspectRatio="none" aria-hidden="true">
            <defs><linearGradient id={gradient} x2="0" y2="100%"><stop stopColor="#34d399" stopOpacity=".24" /><stop offset="100%" stopColor="#34d399" stopOpacity=".015" /></linearGradient></defs>
            {levels.map((level, i) => <line key={i} x2={WIDTH} y1={i * HEIGHT / 4} y2={i * HEIGHT / 4} className="equity-gridline" />)}
            {ticks.map(({ day, percent }) => <line key={day} x1={percent * WIDTH / 100} x2={percent * WIDTH / 100} y2={HEIGHT} className="equity-gridline" />)}
            {points.length > 1 && <polygon points={area} fill={`url(#${gradient})`} />}
            {indexLine && <polyline points={indexLine} className="equity-benchmark-line" />}
            {points.length > 1 && <polyline points={line} className="equity-line" />}
            {active && <>
              <line x1={active.x} x2={active.x} y2={HEIGHT} className="equity-crosshair" />
              <line x2={WIDTH} y1={active.y} y2={active.y} className="equity-crosshair" />
            </>}
          </svg>
          {(active || points.length === 1) && <span className="equity-marker"
            style={{ left: `${(active || last).x / WIDTH * 100}%`, top: `${(active || last).y / HEIGHT * 100}%` }} />}
        </div>
        <div className="equity-y-axis" aria-hidden="true">
          {levels.map((level, i) => <span className="equity-y-tick" key={i}>{money(level)}</span>)}
          {active && <span className="equity-axis-label equity-axis-value" style={{ top: activeY }}>{money(active.equity)}</span>}
        </div>
        <div className="equity-x-axis" aria-hidden="true">
          {ticks.map(({ day, percent }, i) => <span key={day} className={ticks.length > 3 && i > 0 && i < ticks.length - 1 && i !== 2 ? 'equity-extra-tick' : ''}
            style={{ left: `${percent}%` }}>{axisDate.format(day)}</span>)}
          {active && <time className="equity-axis-label equity-axis-date" dateTime={active.date}
            style={{ '--crosshair-x': activeX }}>{active.date}</time>}
        </div>
      </div>
    </>}
  </section>;
}
