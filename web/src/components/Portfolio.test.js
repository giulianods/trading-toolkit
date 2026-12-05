import { fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import Portfolio from './Portfolio';
import { fetchPortfolio, savePortfolioOpening } from '../api';

jest.mock('../api', () => ({ fetchPortfolio: jest.fn(), savePortfolioOpening: jest.fn() }));

test('edits the dated opening balance, reloads holdings and renders undefined performance ratios', async () => {
  const market = { id: 'us-alpaca', country: 'us', provider: 'alpaca', label: 'US Alpaca' };
  const snapshot = { version: '0-0', currency: 'USD', initialCapital: 100000, cash: 100000, equity: 100000,
    marketValue: 0, realizedPnl: 0, unrealizedPnl: 0, totalPnl: 0, returnPercent: 0, positions: [], history: [],
    trades: [], performance: { winningExits: 0, losingExits: 0, flatExits: 0 } };
  const inceptionAt = '2025-01-01T10:00:00.000Z';
  fetchPortfolio.mockResolvedValueOnce(snapshot).mockResolvedValueOnce({ ...snapshot,
    inceptionAt, initialCapital: 2500, cash: 2500, equity: 2500, version: '1-0' });
  savePortfolioOpening.mockRejectedValueOnce(new Error('Portfolio changed')).mockResolvedValueOnce({ version: '1-0' });
  render(<Portfolio market={market} />);
  expect((await screen.findByText('Sharpe ratio')).nextElementSibling).toHaveTextContent('—');
  expect(screen.getByText('Win/loss ratio')).toBeVisible();
  fireEvent.click(screen.getByRole('button', { name: 'Edit opening balance' }));
  fireEvent.change(screen.getByLabelText('Starting capital (USD)'), { target: { value: '2500' } });
  fireEvent.change(screen.getByLabelText('Inception time (UTC)'), { target: { value: '2025-01-01T10:00' } });
  fireEvent.click(screen.getByRole('button', { name: 'Save opening balance' }));
  expect(await screen.findByRole('alert')).toHaveTextContent('Portfolio changed');
  expect(savePortfolioOpening).toHaveBeenCalledWith(market, snapshot.version, '2500', inceptionAt);
  fireEvent.click(screen.getByRole('button', { name: 'Save opening balance' }));
  await waitFor(() => expect(fetchPortfolio).toHaveBeenCalledTimes(2));
  expect(await screen.findByText('No open positions. Starting capital: $2,500.00.')).toBeVisible();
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
