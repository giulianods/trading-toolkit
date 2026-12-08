import { fireEvent, render, screen, within } from '@testing-library/react';
import Portfolio from './Portfolio';
import TradePriceChart from './TradePriceChart';
import { createPortfolio, fetchPortfolio, fetchPortfolioBenchmark, fetchPortfolios, fetchQuoteHistory } from '../api';

jest.mock('../api', () => ({
  createPortfolio: jest.fn(), fetchPortfolio: jest.fn(), fetchPortfolioBenchmark: jest.fn(),
  fetchPortfolios: jest.fn(), fetchQuoteHistory: jest.fn(),
}));

const defaultAccount = { id: 'default', name: 'Default portfolio' };
beforeEach(() => {
  fetchPortfolios.mockResolvedValue([defaultAccount]);
  fetchPortfolioBenchmark.mockResolvedValue(null);
  fetchQuoteHistory.mockClear();
});

test('shows calculation help on demand and omits the opening balance panel', async () => {
  const market = { id: 'us-alpaca', country: 'us', provider: 'alpaca', label: 'US Alpaca' };
  const snapshot = { version: '0-0', currency: 'USD', initialCapital: 100000, cash: 100000, equity: 100000,
    marketValue: 0, realizedPnl: 0, unrealizedPnl: 0, totalPnl: 0, returnPercent: 0, positions: [], history: [],
    trades: [], performance: { winningExits: 0, losingExits: 0, flatExits: 0 } };
  fetchPortfolio.mockResolvedValueOnce(snapshot);
  render(<Portfolio market={market} />);
  expect((await screen.findByText('Sharpe ratio')).nextElementSibling).toHaveTextContent('—');
  expect(screen.getByText('Win/loss ratio')).toBeVisible();
  expect(screen.queryByRole('heading', { name: 'Opening balance' })).toBeNull();
  expect(screen.queryByText(/0% risk-free rate/)).toBeNull();
  const sharpeHelp = screen.getByRole('button', { name: 'About Sharpe ratio' });
  fireEvent.click(sharpeHelp);
  expect(sharpeHelp).toHaveAttribute('aria-expanded', 'true');
  expect(screen.getByText(/0% risk-free rate/)).toBeVisible();
  const volatilityHelp = screen.getByRole('button', { name: 'About Annualized volatility' });
  fireEvent.click(volatilityHelp);
  expect(sharpeHelp).toHaveAttribute('aria-expanded', 'false');
  expect(screen.getByText(/365.25-day year/)).toBeVisible();
});

test('shows only fully closed trades and loads their charts and fills on expansion', async () => {
  const openedAt = '2026-04-01T10:00:00Z';
  const soldAt = '2026-04-02T10:00:00Z';
  const buy = { id: 'buy', ticker: 'ABC', side: 'buy', quantity: 3, price: 10, fees: 0, executedAt: openedAt };
  const add = { ...buy, id: 'add', quantity: 1, price: 18, fees: 2, executedAt: '2026-04-01T11:00:00Z' };
  const trim = { ...add, id: 'trim', side: 'sell', price: 13, fees: 0, executedAt: '2026-04-01T12:00:00Z' };
  const sell = { id: 'sell', ticker: 'ABC', side: 'sell', quantity: 3, price: 16, fees: 1, executedAt: soldAt };
  const open = { ...buy, id: 'open', ticker: 'XYZ' };
  const quotes = Array.from({ length: 185 }, (_, i) => new Date(Date.UTC(2026, 0, 1 + i)))
    .filter(date => date.getUTCDay() % 6 !== 0)
    .map(date => ({ day: date.toISOString().slice(0, 10), o: 11, h: 14, l: 9, c: 12 }))
    .filter(quote => quote.day !== soldAt.slice(0, 10));
  fetchQuoteHistory.mockResolvedValueOnce(quotes);
  fetchPortfolio.mockResolvedValueOnce({ currency: 'RON', initialCapital: 1000, cash: 980, equity: 1010, marketValue: 30,
    realizedPnl: 10, unrealizedPnl: 0, totalPnl: 10, returnPercent: 1, positions: [], history: [], trades: [sell, trim, add, buy, open],
    tradeHistory: [{ ticker: 'ABC', openedAt, closedAt: soldAt, boughtQuantity: 4, soldQuantity: 4,
      remainingQuantity: 0, buyCost: 50, sellProceeds: 60, realizedPnl: 10, fillIds: ['buy', 'add', 'trim', 'sell'] },
    { ticker: 'XYZ', openedAt, boughtQuantity: 3, soldQuantity: 1, remainingQuantity: 2, fillIds: ['open'] }] });
  render(<Portfolio market={{ id: 'ro-bvb', country: 'ro', provider: 'bvb', label: 'RO BVB' }} />);
  const table = await screen.findByRole('table', { name: 'Trade history' });
  expect(within(table).queryByText('XYZ')).toBeNull();
  expect(fetchQuoteHistory).not.toHaveBeenCalled();
  const toggle = within(table).getByRole('button', { name: 'ABC' });
  fireEvent.click(toggle);
  const fills = within(table).getByRole('table', { name: /ABC fills/ });
  const chart = within(table).getByRole('figure', { name: /ABC price chart/ });
  expect(await within(chart).findByText('Daily candlesticks')).toBeVisible();
  const candles = chart.querySelectorAll('.trade-candle');
  const before = quotes.filter(q => q.day < openedAt.slice(0, 10));
  const after = quotes.filter(q => q.day > soldAt.slice(0, 10));
  expect(candles).toHaveLength(76);
  expect(candles[0]).toHaveTextContent(before.at(-45).day);
  expect(candles[75]).toHaveTextContent(after[29].day);
  const buyPoint = within(chart).getByRole('button', { name: /Buy 3 at .*10.* on 2026-04-01/ });
  const sellPoint = within(chart).getByRole('button', { name: /Sell 3 at .*16.* on 2026-04-02/ });
  expect(parseFloat(sellPoint.style.left)).toBeGreaterThan(parseFloat(buyPoint.style.left));
  expect(parseFloat(sellPoint.style.top)).toBeLessThan(parseFloat(buyPoint.style.top));
  expect(parseFloat(buyPoint.style.left)).toBeCloseTo(Number(candles[45].querySelector('line').getAttribute('x1')) / 10);
  const rays = chart.querySelectorAll('.trade-execution-ray');
  const lastWickX = Number(candles[75].querySelector('line').getAttribute('x1'));
  expect(rays).toHaveLength(2);
  for (const [i, marker] of [buyPoint, sellPoint].entries()) {
    expect(Number(rays[i].getAttribute('x1')) / 10).toBeCloseTo(parseFloat(marker.style.left));
    expect(Number(rays[i].getAttribute('y1')) / 2.2).toBeCloseTo(parseFloat(marker.style.top));
    expect(rays[i].getAttribute('y2')).toBe(rays[i].getAttribute('y1'));
    expect(Number(rays[i].getAttribute('x2'))).toBeLessThan(1000);
    expect(Number(rays[i].getAttribute('x2'))).toBeGreaterThan(lastWickX);
  }
  const guides = within(chart).getByRole('group', { name: 'Price change from average buy' });
  const price = new Intl.NumberFormat(undefined, { style: 'currency', currency: 'RON' });
  const lines = chart.querySelectorAll('.trade-return-guide');
  const labels = guides.querySelectorAll('span');
  expect(Array.from(labels, label => label.textContent)).toEqual([
    '+50%', '+45%', '+40%', '+35%', '+30%', '+25%', '+20%', '+15%', '+10%', '+5%', '−5%', '−10%', '−15%',
  ]);
  expect(within(guides).getByText('+5%')).toHaveAttribute('title', price.format(12.6));
  expect(within(guides).getByText('−15%')).toHaveAttribute('title', price.format(10.2));
  expect(lines).toHaveLength(labels.length);
  for (const [i, label] of Array.from(labels).entries()) {
    expect(Number(lines[i].getAttribute('y1'))).toBeCloseTo(parseFloat(label.style.top) * 2.2);
  }
  expect(within(fills).getAllByRole('row').slice(1).map(row => row.cells[1].textContent)).toEqual(['buy', 'buy', 'sell', 'sell']);
  expect(within(screen.getByRole('table', { name: 'Activity' })).getAllByRole('row')).toHaveLength(6);
  fireEvent.click(toggle);
  expect(within(table).queryByRole('table', { name: /ABC fills/ })).toBeNull();
});

test('leaves room for the exit ray when the final fill is on the latest candle', async () => {
  const quotes = Array.from({ length: 30 }, (_, i) => ({
    day: `2026-04-${String(i + 1).padStart(2, '0')}`, o: 11, h: 14, l: 9, c: 12,
  }));
  const fills = [
    { side: 'buy', quantity: 3, price: 10, executedAt: '2026-04-01T10:00:00Z' },
    { side: 'sell', quantity: 3, price: 10, executedAt: '2026-04-30T10:00:00Z' },
  ];
  fetchQuoteHistory.mockResolvedValueOnce(quotes);
  render(<TradePriceChart market={{ country: 'ro' }} ticker="ABC" fills={fills} currency="RON" />);
  const chart = screen.getByRole('figure', { name: /ABC price chart/ });
  expect(await within(chart).findByText('Daily candlesticks')).toBeVisible();
  const entry = chart.querySelector('.trade-execution-ray.trade-ray-entry');
  const exit = chart.querySelector('.trade-execution-ray.trade-ray-exit');
  expect(exit.getAttribute('y1')).toBe(entry.getAttribute('y1'));
  expect(Number(exit.getAttribute('x1'))).toBeGreaterThan(Number(entry.getAttribute('x1')));
  expect(Number(exit.getAttribute('x2')) - Number(exit.getAttribute('x1'))).toBeGreaterThanOrEqual(99.9);
});

test('shares the trade crosshair across candles and volume and supports keyboard navigation', async () => {
  const ohlc = { o: 11, h: 14, l: 9, c: 12 };
  fetchQuoteHistory.mockResolvedValueOnce([
    { ...ohlc, day: '2026-04-01', v: 1500 }, { ...ohlc, day: '2026-04-06' }, { ...ohlc, day: '2026-04-07', v: 0 },
  ]);
  const fills = [
    { side: 'buy', quantity: 3, price: 10, executedAt: '2026-04-01T10:00:00Z' },
    { side: 'sell', quantity: 3, price: 12, executedAt: '2026-04-02T10:00:00Z' },
  ];
  render(<TradePriceChart market={{ country: 'ro' }} ticker="ABC" fills={fills} currency="RON" />);
  const chart = screen.getByRole('figure', { name: /ABC price chart/ });
  const plot = within(chart).getByRole('group', { name: /Trade price chart/ });
  await within(chart).findByText('Volume');
  const volume = chart.querySelector('.trade-volume-plot');
  expect(volume.querySelectorAll('.trade-volume-bar')).toHaveLength(2);
  const wick = plot.querySelector('.trade-candle line');
  const volumeBar = volume.querySelector('.trade-volume-bar');
  expect(Number(volumeBar.getAttribute('x')) + Number(volumeBar.getAttribute('width')) / 2)
    .toBeCloseTo(Number(wick.getAttribute('x1')));
  plot.getBoundingClientRect = () => ({ left: 100, top: 100, width: 500, height: 300 });
  volume.getBoundingClientRect = () => ({ left: 100, top: 410, width: 500, height: 80 });
  const move = (element, clientY) => fireEvent(element, new MouseEvent('pointermove', { bubbles: true, clientX: 150, clientY }));
  move(plot, 250);
  const dateLabel = () => chart.querySelector('.equity-axis-date');
  const readout = document.getElementById(plot.getAttribute('aria-describedby'));
  expect(dateLabel()).toHaveTextContent('2026-04-01');
  expect(readout).toHaveTextContent(`Volume ${new Intl.NumberFormat().format(1500)}`);
  expect(chart.querySelector('.trade-price-axis .trade-crosshair-label')).toBeVisible();
  expect(Number(plot.querySelectorAll('.trade-crosshair')[1].getAttribute('y1'))).toBeCloseTo(110);
  expect(volume.querySelector('.trade-crosshair').getAttribute('x1')).toBe(plot.querySelector('.trade-crosshair').getAttribute('x1'));
  move(volume, 450);
  expect(volume.querySelectorAll('.trade-crosshair')).toHaveLength(2);
  expect(chart.querySelector('.trade-volume-axis .trade-crosshair-label')).toHaveTextContent(new Intl.NumberFormat().format(1500));
  fireEvent.keyDown(plot, { key: 'ArrowRight' });
  expect(dateLabel()).toHaveTextContent('2026-04-02');
  expect(readout).toHaveTextContent('No stored daily prices for this session.');
  fireEvent.keyDown(plot, { key: 'Escape' });
  expect(dateLabel()).toBeNull();
});

test('switches between separate manager track records and selects a newly created portfolio', async () => {
  const market = { id: 'ro-bvb', country: 'ro', provider: 'bvb', label: 'RO BVB' };
  const trend = { id: 'trend', name: 'Trend manager', strategy: 'Momentum' };
  const value = { id: 'value', name: 'Value manager' };
  const snapshot = { currency: 'USD', initialCapital: 100000, cash: 100000, marketValue: 0,
    totalPnl: 0, returnPercent: 0, realizedPnl: 0, unrealizedPnl: 0, positions: [], history: [], trades: [] };
  let releaseTrend;
  fetchPortfolios.mockResolvedValueOnce([defaultAccount, trend]).mockResolvedValueOnce([defaultAccount, trend, value]);
  fetchPortfolio.mockImplementation((market, signal, portfolioId) => portfolioId === trend.id
    ? new Promise(resolve => { releaseTrend = resolve; })
    : Promise.resolve({ ...snapshot, equity: portfolioId === value.id ? 93000 : 100000,
      positions: portfolioId === value.id ? [{ ticker: 'VALUE', quantity: 1 }] : [] }));
  createPortfolio.mockResolvedValueOnce(value);
  render(<Portfolio market={market} />);
  const selector = screen.getByRole('combobox', { name: 'Manager portfolio' });
  await screen.findByRole('option', { name: /Trend manager/ });
  fireEvent.change(selector, { target: { value: trend.id } });
  expect(screen.getByRole('status')).toHaveTextContent('Loading portfolio');
  fireEvent.click(screen.getByRole('button', { name: 'New portfolio' }));
  fireEvent.change(screen.getByLabelText('Name'), { target: { value: value.name } });
  fireEvent.change(screen.getByLabelText('Portfolio ID'), { target: { value: value.id } });
  fireEvent.click(screen.getByRole('button', { name: 'Create portfolio' }));
  expect(await screen.findByText('VALUE')).toBeVisible();
  expect(selector).toHaveValue(value.id);
  expect(fetchPortfolio).toHaveBeenLastCalledWith(market, expect.any(AbortSignal), value.id);
  releaseTrend({ ...snapshot, equity: 120000, positions: [{ ticker: 'TREND', quantity: 1 }] });
  expect(screen.queryByText('TREND')).toBeNull();
  fireEvent.change(selector, { target: { value: defaultAccount.id } });
  expect(await screen.findByText(/^No open positions/)).toBeVisible();
  expect(screen.queryByText('VALUE')).toBeNull();
});
