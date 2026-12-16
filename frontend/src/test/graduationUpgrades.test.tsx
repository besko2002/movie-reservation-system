import { render, screen, waitFor, act } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { describe, it, expect, vi, beforeEach, afterEach } from 'vitest';
import { MemoryRouter, Route, Routes } from 'react-router';
import { MyTicketsPage } from '../pages/MyTicketsPage';
import { SeatSelectionPage } from '../pages/SeatSelectionPage';
import { AdminCheckInPage } from '../pages/admin/AdminCheckInPage';
import { AuthContext } from '../context/useAuth';
import * as ticketsApi from '../api/ticketsApi';
import * as schedulesApi from '../api/schedulesApi';
import * as seatsApi from '../api/seatsApi';
import * as adminApi from '../api/adminApi';
import { ApiException } from '../api/client';
import type { TicketDto } from '../types/ticket';
import type { ScheduleDto } from '../types/schedule';
import type { SeatMapDto } from '../types/seat';

const mockUserContext = {
  user: { id: 42, email: 'guest@example.com', name: 'Guest User', role: 'USER' as const },
  token: 'mock-user-token',
  isLoading: false,
  login: vi.fn(),
  register: vi.fn(),
  logout: vi.fn(),
  refreshUser: vi.fn(),
};

const mockAdminContext = {
  user: { id: 1, email: 'admin@cinema.local', name: 'Box Office Staff', role: 'ADMIN' as const },
  token: 'mock-admin-token',
  isLoading: false,
  login: vi.fn(),
  register: vi.fn(),
  logout: vi.fn(),
  refreshUser: vi.fn(),
};

class MockEventSource {
  static instances: MockEventSource[] = [];
  readonly url: string;
  onopen: ((ev: Event) => void) | null = null;
  onerror: ((ev: Event) => void) | null = null;
  closed = false;
  private listeners = new Map<string, Set<EventListener>>();

  constructor(url: string) {
    this.url = url;
    MockEventSource.instances.push(this);
  }

  addEventListener(type: string, listener: EventListener): void {
    const set = this.listeners.get(type) ?? new Set<EventListener>();
    set.add(listener);
    this.listeners.set(type, set);
  }

  removeEventListener(type: string, listener: EventListener): void {
    this.listeners.get(type)?.delete(listener);
  }

  close(): void {
    this.closed = true;
  }

  emit(type: string, data?: string): void {
    const event = new MessageEvent(type, { data: data ?? '{}' });
    this.listeners.get(type)?.forEach((listener) => listener(event));
  }
}

describe('Server-side MyTicketsPage filtering & signed QR voucher', () => {
  const upcomingTicket: TicketDto = {
    id: 201,
    scheduleId: 10,
    movieTitle: 'Solaris Drift',
    scheduleStartTime: new Date(Date.now() + 48 * 3600 * 1000).toISOString(),
    status: 'PAID',
    totalPrice: 25.0,
    currency: 'eur',
    seatCount: 2,
    seats: [
      { rowLabel: 'B', seatNumber: 3, type: 'NORMAL', price: 12.5 },
      { rowLabel: 'B', seatNumber: 4, type: 'NORMAL', price: 12.5 },
    ],
    paidAt: new Date().toISOString(),
    cancelledAt: null,
    ticketCode: 'CB-AABBCCDDEEFF',
    checkedInAt: null,
  };

  const pastTicket: TicketDto = {
    ...upcomingTicket,
    id: 199,
    movieTitle: 'Archive Classic',
    scheduleStartTime: new Date(Date.now() - 48 * 3600 * 1000).toISOString(),
  };

  const cancelledTicket: TicketDto = {
    ...upcomingTicket,
    id: 198,
    movieTitle: 'Cancelled Feature',
    status: 'REFUNDED',
    cancelledAt: new Date().toISOString(),
  };

  beforeEach(() => {
    vi.restoreAllMocks();
    vi.spyOn(adminApi, 'getAuthConfig').mockResolvedValue({
      googleClientId: null,
      passwordResetEnabled: false,
      maxSeatsPerUser: 6,
      cancellationCutoffHours: 3,
      currency: 'eur',
      holdDurationMinutes: 10,
    });
  });

  it('queries backend server-side when switching ticket tabs and renders signed QR pass modal', async () => {
    const getMyTicketsSpy = vi
      .spyOn(ticketsApi, 'getMyTickets')
      .mockImplementation(async (_page, _size, filter) => {
        if (filter === 'PAST') {
          return {
            content: [pastTicket],
            page: 0,
            size: 10,
            totalElements: 1,
            totalPages: 1,
            last: true,
          };
        }
        if (filter === 'CANCELLED') {
          return {
            content: [cancelledTicket],
            page: 0,
            size: 10,
            totalElements: 1,
            totalPages: 1,
            last: true,
          };
        }
        return {
          content: [upcomingTicket],
          page: 0,
          size: 10,
          totalElements: 1,
          totalPages: 1,
          last: true,
        };
      });

    vi.spyOn(ticketsApi, 'getTicketPass').mockResolvedValue({
      ticketId: 201,
      ticketCode: 'CB-AABBCCDDEEFF',
      verificationCode: '1A2B-3C4D',
      qrPayload: 'v1.201.CB-AABBCCDDEEFF.signedHmacPayload',
      movieTitle: 'Solaris Drift',
      theaterName: 'Grand Hall 1',
      scheduleStartTime: upcomingTicket.scheduleStartTime,
      status: 'PAID',
      totalPrice: 25.0,
      currency: 'eur',
      seats: upcomingTicket.seats,
      paidAt: upcomingTicket.paidAt,
      checkedInAt: null,
    });

    const user = userEvent.setup();

    render(
      <AuthContext.Provider value={mockUserContext}>
        <MemoryRouter initialEntries={['/tickets']}>
          <Routes>
            <Route path="/tickets" element={<MyTicketsPage />} />
          </Routes>
        </MemoryRouter>
      </AuthContext.Provider>,
    );

    expect(await screen.findByRole('heading', { name: 'Solaris Drift' })).toBeInTheDocument();
    expect(getMyTicketsSpy).toHaveBeenCalledWith(0, 10, 'UPCOMING');

    // Open voucher modal and verify signed QR pass renders
    await user.click(screen.getByRole('button', { name: /View voucher/i }));
    expect(await screen.findByRole('img', { name: /Signed QR pass for ticket CB-AABBCCDDEEFF/i })).toBeInTheDocument();
    expect(screen.getByText('1A2B-3C4D')).toBeInTheDocument();
    await user.click(screen.getByRole('button', { name: /Close voucher/i }));

    // Switch to Past tab -> queries backend with filter=PAST
    await user.click(screen.getByRole('button', { name: /Past showtimes/i }));
    expect(await screen.findByRole('heading', { name: 'Archive Classic' })).toBeInTheDocument();
    expect(getMyTicketsSpy).toHaveBeenCalledWith(0, 10, 'PAST');

    // Switch to Cancelled tab -> queries backend with filter=CANCELLED
    await user.click(screen.getByRole('button', { name: /Cancelled & refunded/i }));
    expect(await screen.findByRole('heading', { name: 'Cancelled Feature' })).toBeInTheDocument();
    expect(getMyTicketsSpy).toHaveBeenCalledWith(0, 10, 'CANCELLED');
  });
});

describe('SeatSelectionPage live SSE updates & dynamic booking policy', () => {
  const originalEventSource = globalThis.EventSource;

  const mockSchedule: ScheduleDto = {
    id: 55,
    movie: { id: 1, title: 'Midnight Encore', durationMinutes: 112, posterUrl: null, releaseDate: '2026-11-01' },
    theater: { id: 2, name: 'Studio 2', location: 'Level 1', totalSeats: 4 },
    startTime: new Date(Date.now() + 24 * 3600 * 1000).toISOString(),
    endTime: new Date(Date.now() + 26 * 3600 * 1000).toISOString(),
    prices: { basePrice: 15.0, vipPrice: 22.0 },
  };

  const initialMap: SeatMapDto = {
    scheduleId: 55,
    theaterId: 2,
    startTime: mockSchedule.startTime,
    seats: [
      { seatId: 1, rowLabel: 'A', seatNumber: 1, type: 'NORMAL', price: 15.0, status: 'AVAILABLE' },
      { seatId: 2, rowLabel: 'A', seatNumber: 2, type: 'NORMAL', price: 15.0, status: 'AVAILABLE' },
      { seatId: 3, rowLabel: 'A', seatNumber: 3, type: 'VIP', price: 22.0, status: 'AVAILABLE' },
    ],
  };

  const updatedMap: SeatMapDto = {
    ...initialMap,
    seats: [
      { seatId: 1, rowLabel: 'A', seatNumber: 1, type: 'NORMAL', price: 15.0, status: 'BOOKED' },
      { seatId: 2, rowLabel: 'A', seatNumber: 2, type: 'NORMAL', price: 15.0, status: 'HELD' },
      { seatId: 3, rowLabel: 'A', seatNumber: 3, type: 'VIP', price: 22.0, status: 'AVAILABLE' },
    ],
  };

  beforeEach(() => {
    vi.restoreAllMocks();
    MockEventSource.instances = [];
    Object.defineProperty(globalThis, 'EventSource', {
      configurable: true,
      writable: true,
      value: MockEventSource,
    });
  });

  afterEach(() => {
    Object.defineProperty(globalThis, 'EventSource', {
      configurable: true,
      writable: true,
      value: originalEventSource,
    });
  });

  it('subscribes to SSE seat stream, refreshes seats live, uses backend policy, and closes on unmount', async () => {
    vi.spyOn(adminApi, 'getAuthConfig').mockResolvedValue({
      googleClientId: null,
      passwordResetEnabled: false,
      maxSeatsPerUser: 4,
      cancellationCutoffHours: 6,
      currency: 'eur',
      holdDurationMinutes: 10,
    });
    vi.spyOn(schedulesApi, 'getSchedule').mockResolvedValue(mockSchedule);
    const seatMapSpy = vi
      .spyOn(seatsApi, 'getSeatMap')
      .mockResolvedValueOnce(initialMap)
      .mockResolvedValueOnce(initialMap)
      .mockResolvedValue(updatedMap);
    vi.spyOn(seatsApi, 'getMyReservations').mockResolvedValue([]);

    const { unmount } = render(
      <AuthContext.Provider value={mockUserContext}>
        <MemoryRouter initialEntries={['/book/55']}>
          <Routes>
            <Route path="/book/:scheduleId" element={<SeatSelectionPage />} />
          </Routes>
        </MemoryRouter>
      </AuthContext.Provider>,
    );

    const seatA1 = await screen.findByRole('checkbox', { name: /Seat A1/i });
    expect(seatA1).toBeEnabled();
    expect(await screen.findByText(/free cancellation until 6 hours before the show/i)).toBeInTheDocument();

    expect(MockEventSource.instances).toHaveLength(1);
    const stream = MockEventSource.instances[0];
    expect(stream.url).toBe('/api/schedules/55/seats/stream');

    act(() => {
      stream.emit('connected', JSON.stringify({ scheduleId: 55 }));
    });
    expect(await screen.findByText(/LIVE SEAT MAP/i)).toBeInTheDocument();

    // Another user books A1 and holds A2 -> SSE event triggers live refresh
    seatMapSpy.mockResolvedValue(updatedMap);
    act(() => {
      stream.emit(
        'seat-change',
        JSON.stringify({ scheduleId: 55, type: 'SEATS_BOOKED', seatIds: [1, 2] }),
      );
    });

    await waitFor(() => {
      expect(screen.getByRole('checkbox', { name: /Seat A1.*Booked/i })).toBeDisabled();
      expect(screen.getByRole('checkbox', { name: /Seat A2.*Held by someone/i })).toBeDisabled();
    });

    unmount();
    expect(stream.closed).toBe(true);
  });
});

describe('AdminCheckInPage staff scanner UI', () => {
  beforeEach(() => {
    vi.restoreAllMocks();
  });

  it('verifies a signed QR payload and displays ADMITTED, then shows DENIED on replay 409', async () => {
    const checkInSpy = vi
      .spyOn(adminApi, 'checkInTicket')
      .mockResolvedValueOnce({
        ticketId: 501,
        ticketCode: 'CB-112233445566',
        movieTitle: 'Apex Horizon',
        theaterName: 'IMAX Hall',
        scheduleStartTime: '2026-12-20T19:30:00Z',
        seatCount: 2,
        seats: [
          { rowLabel: 'C', seatNumber: 1, type: 'VIP', price: 22 },
          { rowLabel: 'C', seatNumber: 2, type: 'VIP', price: 22 },
        ],
        checkedInAt: '2026-12-20T19:15:00Z',
        checkedInBy: 1,
        verifiedBySignature: true,
      })
      .mockRejectedValueOnce(
        new ApiException({
          timestamp: new Date().toISOString(),
          status: 409,
          error: 'Conflict',
          message: 'Ticket 501 (CB-112233445566) has already been checked in',
          path: '/api/admin/tickets/check-in',
        }),
      );

    const user = userEvent.setup();

    render(
      <AuthContext.Provider value={mockAdminContext}>
        <MemoryRouter initialEntries={['/admin/check-in']}>
          <Routes>
            <Route path="/admin/check-in" element={<AdminCheckInPage />} />
          </Routes>
        </MemoryRouter>
      </AuthContext.Provider>,
    );

    const input = screen.getByLabelText(/Signed QR Payload or Ticket Code/i);
    const submitBtn = screen.getByRole('button', { name: /Verify & Check In/i });

    const signedPayload = 'v1.501.CB-112233445566.validBase64UrlHmac';
    await user.type(input, signedPayload);
    await user.click(submitBtn);

    expect(checkInSpy).toHaveBeenCalledWith({ qrPayload: signedPayload });
    expect(await screen.findByText(/✓ ADMITTED/i)).toBeInTheDocument();
    expect(screen.getByText(/HMAC-SHA256 Signature Verified/i)).toBeInTheDocument();
    expect(screen.getByText('Apex Horizon')).toBeInTheDocument();
    expect(screen.getByText(/C1 · C2/i)).toBeInTheDocument();

    // Replay same pass via manual code -> 409 Entry Denied
    await user.type(input, 'CB-112233445566');
    await user.click(submitBtn);

    expect(checkInSpy).toHaveBeenLastCalledWith({ ticketCode: 'CB-112233445566' });
    const alert = await screen.findByRole('alert');
    expect(alert).toHaveTextContent(/ENTRY DENIED/i);
    expect(alert).toHaveTextContent(/already been checked in/i);
  });
});
