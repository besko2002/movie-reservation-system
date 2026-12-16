import { request } from './client';
import type { PageResponse } from '../types/api';
import type {
  TicketCheckoutResponse,
  TicketDto,
  TicketFilterParam,
  TicketPassDto,
} from '../types/ticket';

export async function checkoutTicket(scheduleId: number): Promise<TicketCheckoutResponse> {
  return request<TicketCheckoutResponse>('/api/tickets', {
    method: 'POST',
    body: JSON.stringify({ scheduleId }),
  });
}

export async function getMyTickets(
  page = 0,
  size = 20,
  filter?: TicketFilterParam,
): Promise<PageResponse<TicketDto>> {
  const params = new URLSearchParams({
    page: String(page),
    size: String(size),
  });
  if (filter && filter !== 'ALL') {
    params.set('filter', filter);
  }
  return request<PageResponse<TicketDto>>(`/api/tickets/me?${params.toString()}`);
}

export async function getTicket(id: number): Promise<TicketDto> {
  return request<TicketDto>(`/api/tickets/${id}`);
}

export async function getTicketPass(id: number): Promise<TicketPassDto> {
  return request<TicketPassDto>(`/api/tickets/${id}/pass`);
}

export async function cancelTicket(id: number): Promise<void> {
  return request<void>(`/api/tickets/${id}`, {
    method: 'DELETE',
  });
}
