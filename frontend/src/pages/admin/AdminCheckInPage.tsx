import React, { useState, useRef } from 'react';
import { AdminLayout } from './AdminLayout';
import * as adminApi from '../../api/adminApi';
import { ApiException } from '../../api/client';
import type { TicketCheckInResponse } from '../../types/ticket';
import { formatFullDateTime } from '../../utils/dateUtils';

interface ScanHistoryEntry {
  id: string;
  timestamp: string;
  input: string;
  status: 'ADMITTED' | 'DENIED';
  summary: string;
  detail: string;
}

export function AdminCheckInPage(): React.JSX.Element {
  const [scanInput, setScanInput] = useState<string>('');
  const [isCheckingIn, setIsCheckingIn] = useState<boolean>(false);
  const [lastAdmitted, setLastAdmitted] = useState<TicketCheckInResponse | null>(null);
  const [errorMessage, setErrorMessage] = useState<string | null>(null);
  const [history, setHistory] = useState<ScanHistoryEntry[]>([]);
  const inputRef = useRef<HTMLInputElement>(null);

  const handleSubmit = async (e: React.FormEvent<HTMLFormElement>) => {
    e.preventDefault();
    const trimmed = scanInput.trim();
    if (!trimmed) {
      setErrorMessage('Enter or scan a signed QR payload (v1.…) or ticket code (CB-…).');
      setLastAdmitted(null);
      return;
    }

    setIsCheckingIn(true);
    setErrorMessage(null);
    setLastAdmitted(null);

    const payload = trimmed.startsWith('v1.')
      ? { qrPayload: trimmed }
      : { ticketCode: trimmed.toUpperCase() };

    try {
      const result = await adminApi.checkInTicket(payload);
      setLastAdmitted(result);
      const seatList = result.seats.map((s) => `${s.rowLabel}${s.seatNumber}`).join(', ');
      setHistory((prev) => [
        {
          id: `${Date.now()}-${result.ticketId}`,
          timestamp: new Date().toLocaleTimeString(),
          input: result.ticketCode,
          status: 'ADMITTED',
          summary: `${result.movieTitle} (${result.theaterName})`,
          detail: `Seats: ${seatList || `${result.seatCount} seat(s)`} · ${
            result.verifiedBySignature ? 'HMAC-SHA256 verified' : 'Manual code'
          }`,
        },
        ...prev.slice(0, 19),
      ]);
      setScanInput('');
      inputRef.current?.focus();
    } catch (err) {
      const msg =
        err instanceof ApiException
          ? err.message
          : err instanceof Error
          ? err.message
          : 'Check-in failed.';
      setErrorMessage(msg);
      setHistory((prev) => [
        {
          id: `${Date.now()}-err`,
          timestamp: new Date().toLocaleTimeString(),
          input: trimmed.length > 36 ? `${trimmed.slice(0, 36)}…` : trimmed,
          status: 'DENIED',
          summary: 'Entry denied',
          detail: msg,
        },
        ...prev.slice(0, 19),
      ]);
    } finally {
      setIsCheckingIn(false);
    }
  };

  const handleReset = () => {
    setScanInput('');
    setLastAdmitted(null);
    setErrorMessage(null);
    inputRef.current?.focus();
  };

  return (
    <AdminLayout
      title="Box-Office Check-In Scanner"
      subtitle="Verify HMAC-SHA256 signed QR passes or manual ticket codes and admit guests atomically."
    >
      <div
        style={{
          display: 'grid',
          gridTemplateColumns: 'repeat(auto-fit, minmax(320px, 1fr))',
          gap: 'var(--space-6)',
          alignItems: 'start',
        }}
      >
        {/* Scanner Input Panel */}
        <section
          aria-label="Ticket check-in form"
          style={{
            background: 'var(--paper)',
            border: '3px solid var(--ink)',
            boxShadow: 'var(--shadow)',
            padding: 'var(--space-6)',
          }}
        >
          <div className="kicker" style={{ color: 'var(--teal)' }}>
            Cryptographic Pass Verification
          </div>
          <h2 style={{ marginTop: 'var(--space-1)', marginBottom: 'var(--space-3)' }}>
            Scan QR Pass or Enter Code
          </h2>
          <p className="soft" style={{ fontSize: '14px', lineHeight: 1.5, marginBottom: 'var(--space-4)' }}>
            Scan a customer&apos;s QR code with a USB/Bluetooth scanner or paste the signed payload
            (<code>v1.&lt;id&gt;.&lt;code&gt;.&lt;hmac&gt;</code>) or ticket code (<code>CB-…</code>).
          </p>

          <form onSubmit={(e) => void handleSubmit(e)}>
            <label
              htmlFor="check-in-input"
              style={{ display: 'block', fontSize: '13px', fontWeight: 700, marginBottom: '6px' }}
            >
              Signed QR Payload or Ticket Code
            </label>
            <input
              ref={inputRef}
              id="check-in-input"
              type="text"
              autoComplete="off"
              placeholder="v1.42.CB-A1B2C3D4E5F6.<hmac> or CB-A1B2C3D4E5F6"
              value={scanInput}
              onChange={(e) => setScanInput(e.target.value)}
              style={{
                width: '100%',
                padding: '12px 14px',
                border: '2px solid var(--ink)',
                borderRadius: '4px',
                background: '#fff',
                fontFamily: 'monospace',
                fontSize: '14px',
              }}
            />

            <div style={{ display: 'flex', gap: 'var(--space-3)', marginTop: 'var(--space-4)' }}>
              <button
                type="submit"
                className="btn red"
                disabled={isCheckingIn}
                style={{ flex: 1 }}
              >
                {isCheckingIn ? 'Verifying…' : 'Verify & Check In'}
              </button>
              <button
                type="button"
                className="btn"
                onClick={handleReset}
                disabled={isCheckingIn}
              >
                Clear
              </button>
            </div>
          </form>

          {/* Admitted Confirmation Card */}
          {lastAdmitted && (
            <div
              role="status"
              aria-live="polite"
              style={{
                marginTop: 'var(--space-6)',
                background: '#e6f7f4',
                border: '3px solid var(--teal)',
                padding: 'var(--space-4)',
              }}
            >
              <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', flexWrap: 'wrap', gap: '8px' }}>
                <span className="badge" style={{ background: 'var(--teal)', color: '#fff', padding: '4px 10px' }}>
                  ✓ ADMITTED
                </span>
                <span style={{ fontSize: '12px', fontWeight: 700, color: 'var(--teal)' }}>
                  {lastAdmitted.verifiedBySignature
                    ? 'HMAC-SHA256 Signature Verified'
                    : 'Manual Ticket Code Lookup'}
                </span>
              </div>

              <h3 style={{ marginTop: 'var(--space-3)', fontSize: '20px' }}>
                {lastAdmitted.movieTitle}
              </h3>
              <p className="soft" style={{ fontSize: '13px', marginTop: '4px' }}>
                {lastAdmitted.theaterName} · {formatFullDateTime(lastAdmitted.scheduleStartTime)}
              </p>

              <div
                style={{
                  display: 'grid',
                  gridTemplateColumns: '1fr 1fr',
                  gap: 'var(--space-3)',
                  marginTop: 'var(--space-4)',
                  fontSize: '13px',
                }}
              >
                <div>
                  <span className="soft">TICKET CODE</span>
                  <div style={{ fontFamily: 'monospace', fontWeight: 800 }}>
                    {lastAdmitted.ticketCode}
                  </div>
                </div>
                <div>
                  <span className="soft">SEATS ({lastAdmitted.seatCount})</span>
                  <div style={{ fontWeight: 800 }}>
                    {lastAdmitted.seats.map((s) => `${s.rowLabel}${s.seatNumber}`).join(' · ')}
                  </div>
                </div>
              </div>
            </div>
          )}

          {/* Denied / Error Alert */}
          {errorMessage && (
            <div
              className="error-banner"
              role="alert"
              style={{ marginTop: 'var(--space-6)' }}
            >
              <strong>✕ ENTRY DENIED:</strong> {errorMessage}
            </div>
          )}
        </section>

        {/* Session Scan Audit Log */}
        <section
          aria-label="Recent check-in scans"
          style={{
            background: 'var(--paper)',
            border: '3px solid var(--ink)',
            boxShadow: 'var(--shadow)',
            padding: 'var(--space-6)',
          }}
        >
          <div className="kicker">Shift Activity</div>
          <h2 style={{ marginTop: 'var(--space-1)', marginBottom: 'var(--space-4)' }}>
            Recent Scans
          </h2>

          {history.length === 0 ? (
            <p className="soft" style={{ fontSize: '14px' }}>
              No tickets scanned in this session yet. Verified and rejected scans will appear here.
            </p>
          ) : (
            <ul style={{ listStyle: 'none', display: 'flex', flexDirection: 'column', gap: 'var(--space-3)' }}>
              {history.map((entry) => (
                <li
                  key={entry.id}
                  style={{
                    border: '2px solid var(--ink)',
                    background: entry.status === 'ADMITTED' ? '#f4fbf9' : '#fdf2f2',
                    padding: 'var(--space-3)',
                    fontSize: '13px',
                  }}
                >
                  <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', gap: '8px' }}>
                    <span
                      className="badge"
                      style={{
                        background: entry.status === 'ADMITTED' ? 'var(--teal)' : 'var(--red)',
                        color: '#fff',
                        padding: '2px 8px',
                        fontSize: '11px',
                      }}
                    >
                      {entry.status}
                    </span>
                    <span className="soft" style={{ fontSize: '12px', fontFamily: 'monospace' }}>
                      {entry.timestamp}
                    </span>
                  </div>
                  <div style={{ fontWeight: 700, marginTop: '6px' }}>{entry.summary}</div>
                  <div className="soft" style={{ marginTop: '2px' }}>{entry.detail}</div>
                  <div className="soft" style={{ fontFamily: 'monospace', fontSize: '11px', marginTop: '4px' }}>
                    {entry.input}
                  </div>
                </li>
              ))}
            </ul>
          )}
        </section>
      </div>
    </AdminLayout>
  );
}
