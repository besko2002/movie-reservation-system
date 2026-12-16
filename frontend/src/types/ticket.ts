import type { SeatType } from './seat';

export type TicketStatus = 'PENDING_PAYMENT' | 'PAID' | 'CANCELLED' | 'REFUNDED' | 'EXPIRED';

export type TicketFilterParam = 'ALL' | 'UPCOMING' | 'PAST' | 'CANCELLED';

export interface TicketCheckoutResponse {
  ticketId: number;
  status: TicketStatus;
  totalPrice: number;
  currency: string;
  checkoutUrl: string;
  expiresAt: string;
}

export interface TicketSeatDto {
  rowLabel: string;
  seatNumber: number;
  type: SeatType;
  price: number;
}

export interface TicketDto {
  id: number;
  scheduleId: number;
  movieTitle: string;
  scheduleStartTime: string;
  status: TicketStatus;
  totalPrice: number;
  currency: string;
  seatCount: number;
  seats: TicketSeatDto[];
  paidAt: string | null;
  cancelledAt: string | null;
  ticketCode?: string | null;
  checkedInAt?: string | null;
}

export interface TicketPassDto {
  ticketId: number;
  ticketCode: string;
  verificationCode: string;
  qrPayload: string;
  movieTitle: string;
  theaterName: string;
  scheduleStartTime: string;
  status: TicketStatus;
  totalPrice: number;
  currency: string;
  seats: TicketSeatDto[];
  paidAt: string | null;
  checkedInAt: string | null;
}

export interface TicketCheckInResponse {
  ticketId: number;
  ticketCode: string;
  movieTitle: string;
  theaterName: string;
  scheduleStartTime: string;
  seatCount: number;
  seats: TicketSeatDto[];
  checkedInAt: string;
  checkedInBy: number;
  verifiedBySignature: boolean;
}
