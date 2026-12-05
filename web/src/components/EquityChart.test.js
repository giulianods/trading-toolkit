import { fireEvent, render, screen, within } from '@testing-library/react';
import EquityChart from './EquityChart';

const history = [
  { date: '2026-01-01', equity: 1200 },
  { date: '2026-03-20', equity: 1600 },
  { date: '2026-04-04', equity: 1450 },
];
const money = v => `RON ${Number(v).toFixed(2)}`;

test('snaps the cursor to actual dates and supports keyboard navigation and range changes', () => {
  render(<EquityChart history={history} money={money} />);
  const plot = screen.getByRole('group', { name: /Equity chart/ });
  plot.getBoundingClientRect = () => ({ left: 100, width: 400 });
  const readout = document.getElementById(plot.getAttribute('aria-describedby'));
  expect(readout).toHaveTextContent('2026-04-04RON 1450.00');
  // The middle value lies far to the right on a calendar axis.
  const pointer = new MouseEvent('pointermove', { bubbles: true, clientX: 290 });
  fireEvent(plot, pointer);
  expect(readout).toHaveTextContent('2026-03-20RON 1600.00');
  const axes = plot.parentElement;
  expect(axes.querySelector('.equity-axis-date')).toHaveTextContent('2026-03-20');
  expect(axes.querySelector('.equity-axis-value')).toHaveTextContent('RON 1600.00');
  expect(plot.querySelectorAll('.equity-crosshair')).toHaveLength(2);
  fireEvent.keyDown(plot, { key: 'Home' });
  expect(readout).toHaveTextContent('2026-01-01RON 1200.00');
  fireEvent.keyDown(plot, { key: 'ArrowRight' });
  expect(readout).toHaveTextContent('2026-03-20RON 1600.00');
  fireEvent.keyDown(plot, { key: 'Escape' });
  expect(plot.querySelector('.equity-crosshair')).toBeNull();
  expect(axes.querySelector('.equity-axis-label')).toBeNull();
  fireEvent.click(within(screen.getByRole('group', { name: 'Equity date range' })).getByText('1M'));
  fireEvent.keyDown(plot, { key: 'Home' });
  expect(readout).toHaveTextContent('2026-03-20RON 1600.00');
});

test('draws a finite marker for a single flat balance', () => {
  render(<EquityChart history={[{ date: '2026-01-01', equity: 0 }]} money={money} />);
  const plot = screen.getByRole('group', { name: /Equity chart/ });
  expect(plot.querySelector('.equity-marker')).toHaveStyle({ left: '50%', top: '100%' });
});
