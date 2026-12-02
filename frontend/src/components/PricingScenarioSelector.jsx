const PRICING_SCENARIOS = [
  { value: 'before', label: 'Antes' },
  { value: 'after', label: 'Después' },
]

export default function PricingScenarioSelector({
  value, onChange, disabled = false,
  buttonClassName = 'rounded-md px-5 py-2 text-sm font-semibold transition-colors',
  selectedClassName = 'bg-white text-slate-900 shadow-sm dark:bg-stone-700 dark:text-white',
  unselectedClassName = 'text-slate-500 hover:text-slate-700 dark:text-stone-400 dark:hover:text-stone-200',
}) {
  return (
      <div
        className="inline-flex w-fit rounded-lg border border-slate-200 bg-slate-50 p-1 dark:border-stone-700 dark:bg-stone-900"
        role="tablist"
        aria-label="Comparación de markup"
      >
        {PRICING_SCENARIOS.map(option => (
          <button
            key={option.value}
            type="button"
            role="tab"
            aria-selected={value === option.value}
            className={`${buttonClassName} ${value === option.value ? selectedClassName : unselectedClassName}`}
            disabled={disabled}
            onClick={() => onChange(option.value)}
          >
            {option.label}
          </button>
        ))}
      </div>
  )
}
