import { fireEvent, render, screen } from '@testing-library/react';
import Reports from './Reports';
import { fetchReportAgents, fetchReports } from '../api';
jest.mock('../api', () => ({ fetchReportAgents: jest.fn(), fetchReports: jest.fn() }));

beforeEach(() => {
  fetchReportAgents.mockReset().mockResolvedValue([]);
  fetchReports.mockReset();
});

test('switches agent tabs and loads older reports within the active agent', async () => {
  const market = { id: 'ro-bvb', label: 'Romania' };
  const report = { asOf: '2026-11-18', createdAt: '2026-11-18T12:00:00Z', markdown: '# Outlook' };
  fetchReportAgents.mockResolvedValue(['Atlas', 'Scout']);
  fetchReports.mockResolvedValueOnce([{ ...report, id: 'legacy', title: 'Legacy report' }])
    .mockResolvedValueOnce(Array.from({ length: 50 }, (_, i) => ({ ...report, id: `scout-${i}`, title: `Scout report ${i}` })))
    .mockResolvedValueOnce([{ ...report, id: 'older', title: 'Older Scout report' }]);
  render(<Reports market={market} />);
  expect(await screen.findByRole('button', { name: /Legacy report/ })).toBeInTheDocument();
  fireEvent.click(screen.getByRole('button', { name: 'Scout' }));
  expect(await screen.findByRole('button', { name: /Scout report 0/ })).toHaveAttribute('aria-current', 'true');
  expect(screen.queryByRole('button', { name: /Legacy report/ })).not.toBeInTheDocument();
  fireEvent.click(screen.getByRole('button', { name: 'Load older reports' }));
  expect(await screen.findByRole('button', { name: /Older Scout report/ })).toBeInTheDocument();
  expect(fetchReports).toHaveBeenLastCalledWith(market, expect.anything(), 50, 'Scout');
});

test('renders Markdown safely and lets the reader select an older report', async () => {
  fetchReports.mockResolvedValue([
    { id: 'new', title: 'New report', asOf: '2026-11-18', createdAt: '2026-11-18T12:00:00Z', markdown: '# Outlook\n\n**Strong** breadth\n\n<script>alert(1)</script>\n\n[bad](javascript:alert(1))\n\n| A | B |\n| - | - |\n| 1 | 2 |' },
    { id: 'old', title: 'Old report', asOf: '2026-11-15', createdAt: '2026-11-15T12:00:00Z', markdown: '## Earlier outlook\n\nCash remains available.' },
  ]);
  const { container } = render(<Reports market={{ id: 'ro-bvb', label: 'Romania' }} />);
  expect(await screen.findByRole('heading', { name: 'Outlook' })).toBeInTheDocument();
  expect(container.querySelector('.markdown-content strong')).toHaveTextContent('Strong');
  expect(container.querySelector('.markdown-content table')).toBeInTheDocument();
  expect(container.querySelector('script')).toBeNull();
  expect(container.querySelector('a[href^="javascript:"]')).toBeNull();
  fireEvent.click(screen.getByRole('button', { name: /Old report/ }));
  expect(screen.getByRole('heading', { name: 'Earlier outlook' })).toBeInTheDocument();
});

test('shows a fetch error with a retry action', async () => {
  fetchReports.mockRejectedValueOnce(new Error('Reports unavailable')).mockResolvedValueOnce([]);
  render(<Reports market={{ label: 'US' }} />);
  expect(await screen.findByRole('alert')).toHaveTextContent('Reports unavailable');
  fireEvent.click(screen.getByRole('button', { name: 'Refresh reports' }));
  expect(await screen.findByText('No reports yet')).toBeInTheDocument();
});
