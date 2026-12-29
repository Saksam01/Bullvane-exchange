import { useEffect, useRef } from 'react'
import { useReducedMotion } from '../lib/hooks'

type Props = { name: 'tape' | 'rise' | 'leaf' | 'desk' | 'globe' | 'lines'; className?: string; rate?: number }

export function BronzeVideo({ name, className = '', rate = 1 }: Props) {
  const ref = useRef<HTMLVideoElement>(null)
  const still = useReducedMotion()
  useEffect(() => {
    const v = ref.current
    if (!v || still) return
    v.playbackRate = rate
    const io = new IntersectionObserver(
      ([entry]) => {
        if (entry.isIntersecting) {
          if (!v.src) v.src = `/media/${name}.mp4`
          v.play().catch(() => {})
        } else v.pause()
      },
      { rootMargin: '200px' },
    )
    io.observe(v)
    return () => io.disconnect()
  }, [name, still, rate])
  return (
    <video
      ref={ref}
      className={`bronze-video ${className}`}
      poster={`/media/${name}.webp`}
      muted
      loop
      playsInline
      preload="none"
      aria-hidden
      tabIndex={-1}
    />
  )
}
