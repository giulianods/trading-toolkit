import { fireEvent, render, screen, waitFor } from '@testing-library/react';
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
