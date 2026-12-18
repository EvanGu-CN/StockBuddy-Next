/** @type {import('tailwindcss').Config} */
export default {
  content: ['./index.html', './src/**/*.{ts,tsx}'],
  theme: {
    extend: {
      colors: {
        // 语义色板：全部走 CSS 变量（RGB 三元组），支持 `bg-panel/80` 这类透明度修饰。
        ink: 'rgb(var(--sb-ink) / <alpha-value>)',
        side: 'rgb(var(--sb-side) / <alpha-value>)',
        surface: 'rgb(var(--sb-surface) / <alpha-value>)',
        panel: 'rgb(var(--sb-panel) / <alpha-value>)',
        'panel-2': 'rgb(var(--sb-panel-2) / <alpha-value>)',
        line: 'rgb(var(--sb-line) / <alpha-value>)',
        selected: 'rgb(var(--sb-selected) / <alpha-value>)',
        fg: 'rgb(var(--sb-text) / <alpha-value>)',
        'fg-muted': 'rgb(var(--sb-text-sub) / <alpha-value>)',
        primary: 'rgb(var(--sb-primary) / <alpha-value>)',
        'primary-fg': 'rgb(var(--sb-primary-fg) / <alpha-value>)',
        brand: 'rgb(var(--sb-brand) / <alpha-value>)',
        ai: 'rgb(var(--sb-ai) / <alpha-value>)',
        'ai-bg': 'rgb(var(--sb-ai-bg) / <alpha-value>)',
        'ai-border': 'rgb(var(--sb-ai-border) / <alpha-value>)',
        info: 'rgb(var(--sb-info) / <alpha-value>)',
        up: 'rgb(var(--sb-up) / <alpha-value>)',
        down: 'rgb(var(--sb-down) / <alpha-value>)',
        success: 'rgb(var(--sb-success) / <alpha-value>)',
        warning: 'rgb(var(--sb-warning) / <alpha-value>)',
        danger: 'rgb(var(--sb-danger) / <alpha-value>)',
      },
      fontFamily: {
        sans: ['var(--sb-font-sans)'],
        mono: ['var(--sb-font-mono)'],
      },
      fontSize: {
        '2xs': ['10px', { lineHeight: '14px' }],
      },
      boxShadow: {
        card: 'var(--sb-shadow-card)',
        pop: 'var(--sb-shadow-pop)',
      },
      borderRadius: {
        control: 'var(--sb-radius-control)',
        card: 'var(--sb-radius-card)',
      },
      keyframes: {
        'toast-in': {
          from: { opacity: '0', transform: 'translateY(-8px)' },
          to: { opacity: '1', transform: 'translateY(0)' },
        },
        'dialog-in': {
          from: { opacity: '0', transform: 'translateY(6px) scale(0.98)' },
          to: { opacity: '1', transform: 'translateY(0) scale(1)' },
        },
        'drawer-in': {
          from: { opacity: '0', transform: 'translateX(32px)' },
          to: { opacity: '1', transform: 'translateX(0)' },
        },
      },
      animation: {
        'toast-in': 'toast-in 180ms ease-out',
        'dialog-in': 'dialog-in 160ms ease-out',
        'drawer-in': 'drawer-in 200ms ease-out',
      },
    },
  },
  plugins: [],
}
