export function Mark({ size = 22 }: { size?: number }) {
  return (
    <svg width={size} height={size} viewBox="0 0 64 64" aria-hidden className="mark">
      <path d="M10 14c0 15 8 24 22 24s22-9 22-24" fill="none" stroke="currentColor" strokeWidth="5" strokeLinecap="round" />
      <path d="M21 48h22" stroke="currentColor" strokeWidth="5" strokeLinecap="round" />
    </svg>
  )
}

export function Wordmark() {
  return (
    <span className="wordmark">
      <Mark />
      <span>Bullvane</span>
    </span>
  )
}
