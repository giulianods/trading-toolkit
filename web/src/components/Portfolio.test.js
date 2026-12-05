import { fireEvent, render, screen, within } from '@testing-library/react';
import Portfolio from './Portfolio';
import { createPortfolio, fetchPortfolio, fetchPortfolios } from '../api';

jest.mock('../api', () => ({ createPortfolio: jest.fn(), fetchPortfolio: jest.fn(), fetchPortfolios: jest.fn() }));

const defaultAccount = { id: 'default', name: 'Default portfolio' };
beforeEach(() => {
  fetchPortfolios.mockResolvedValue([defaultAccount]);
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

test('shows matched trades with expandable fills alongside the original activity', async () => {
  const openedAt = '2026-04-01T10:00:00Z';
  const soldAt = '2026-04-02T10:00:00Z';
  const buy = { id: 'buy', ticker: 'ABC', side: 'buy', quantity: 3, price: 10, fees: 0, executedAt: openedAt };
  const sell = { id: 'sell', ticker: 'ABC', side: 'sell', quantity: 1, price: 15, fees: 1, executedAt: soldAt };
  fetchPortfolio.mockResolvedValueOnce({ currency: 'RON', initialCapital: 1000, cash: 984, equity: 1014, marketValue: 30,
    realizedPnl: 4, unrealizedPnl: 10, totalPnl: 14, returnPercent: 1.4, positions: [], history: [], trades: [sell, buy],
    tradeHistory: [{ ticker: 'ABC', openedAt, lastFillAt: soldAt, boughtQuantity: 3, soldQuantity: 1,
      remainingQuantity: 2, buyCost: 30, sellProceeds: 14, realizedPnl: 4, fillIds: ['buy', 'sell'] }] });
  render(<Portfolio market={{ id: 'ro-bvb', country: 'ro', provider: 'bvb', label: 'RO BVB' }} />);
  const table = await screen.findByRole('table', { name: 'Trade history' });
  expect(within(table).getByText('Partial exit')).toBeVisible();
  const toggle = within(table).getByRole('button', { name: 'ABC' });
  fireEvent.click(toggle);
  const fills = within(table).getByRole('table', { name: /ABC fills/ });
  expect(within(fills).getAllByRole('row').slice(1).map(row => row.cells[1].textContent)).toEqual(['buy', 'sell']);
  expect(within(screen.getByRole('table', { name: 'Activity' })).getAllByRole('row')).toHaveLength(3);
  fireEvent.click(toggle);
  expect(within(table).queryByRole('table', { name: /ABC fills/ })).toBeNull();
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
