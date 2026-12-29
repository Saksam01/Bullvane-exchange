import { StrictMode } from 'react'
import { createRoot } from 'react-dom/client'
import { createBrowserRouter, Navigate, RouterProvider } from 'react-router'
import '@fontsource/josefin-sans/300.css'
import '@fontsource/josefin-sans/400.css'
import '@fontsource-variable/manrope'
import './styles/base.css'
import { Shell } from './components/Shell'
import { ToastProvider } from './components/Toasts'
import { Landing } from './pages/Landing'
import { SignIn } from './pages/SignIn'
import { Terminal } from './pages/Terminal'
import { Portfolio } from './pages/Portfolio'
import { Ledger } from './pages/Ledger'
import { System } from './pages/System'

const router = createBrowserRouter([
  { path: '/', element: <Landing /> },
  { path: '/signin', element: <SignIn /> },
  {
    element: <Shell />,
    children: [
      { path: '/trade', element: <Navigate to="/trade/INFY" replace /> },
      { path: '/trade/:symbol', element: <Terminal /> },
      { path: '/portfolio', element: <Portfolio /> },
      { path: '/ledger', element: <Ledger /> },
      { path: '/system', element: <System /> },
    ],
  },
  { path: '*', element: <Navigate to="/" replace /> },
])

createRoot(document.getElementById('root')!).render(
  <StrictMode>
    <ToastProvider>
      <RouterProvider router={router} />
    </ToastProvider>
  </StrictMode>,
)
