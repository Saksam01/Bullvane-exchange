type Option<T extends string> = { value: T; label: string; disabled?: boolean }

type Props<T extends string> = {
  options: Option<T>[]
  value: T
  onChange: (v: T) => void
  label: string
  thumbClass?: string
  className?: string
}

export function Segmented<T extends string>({ options, value, onChange, label, thumbClass = '', className = '' }: Props<T>) {
  const index = Math.max(0, options.findIndex((o) => o.value === value))
  const n = options.length
  return (
    <div className={`segmented ${className}`} role="group" aria-label={label}>
      <span className={`thumb ${thumbClass}`} style={{ width: `calc((100% - 6px) / ${n})`, transform: `translateX(${index * 100}%)` }} />
      {options.map((o) => (
        <button key={o.value} type="button" aria-pressed={o.value === value} disabled={o.disabled} onClick={() => onChange(o.value)}>
          {o.label}
        </button>
      ))}
    </div>
  )
}
