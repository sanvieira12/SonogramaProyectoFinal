export function normalizeDecimalString(value) {
  return String(value ?? '').trim().replace(',', '.')
}

function proposedMarkupForVinylFutureCost(cost) {
  if (!Number.isFinite(cost) || cost <= 8.99) return 2
  if (cost <= 10.99) return 2 - ((cost - 8.99) * 0.125)
  if (cost <= 12.99) return 1.75 - ((cost - 10.99) * 0.035)
  if (cost <= 14.99) return 1.68 - ((cost - 12.99) * 0.025)
  if (cost <= 16.99) return 1.63 - ((cost - 14.99) * 0.015)
  if (cost <= 20.99) return 1.6 - ((cost - 16.99) * 0.01)
  if (cost <= 30.99) return 1.56 - ((cost - 20.99) * 0.006)
  if (cost <= 50.99) return 1.5 - ((cost - 30.99) * 0.0025)
  if (cost <= 90.49) return 1.45 - ((cost - 50.99) * (0.05 / 39.5))
  return 1.4
}

export function isEligibleForAutomaticPricing(row) {
  return normalizeCondition(row.condicion) === 'NUEVO'
    && row.pricingMode === 'AUTO'
    && Number(row.unitPriceEur) > 0
}

function isEligibleForNewMarkup(row) {
  return isEligibleForAutomaticPricing(row)
    && normalizeSearchValue(row.supplier).includes('future')
}

export function applyProposedMarkup(rows, form) {
  const rate = Number(normalizeDecimalString(form.eurUyuRate))
  return rows.map(row => {
    if (!isEligibleForNewMarkup(row)) return row
    const markup = proposedMarkupForVinylFutureCost(Number(row.unitPriceEur))
    const realCostEur = Number(row.unitPriceEur) + Number(row.extraCostEur || 0)
    const realCostUyu = realCostEur * rate
    return {
      ...row,
      realCostEur,
      realCostUyu,
      markup,
      finalSalePriceUyu: realCostUyu * markup,
      proposedMarkupScenario: true,
    }
  })
}

function normalizeSearchValue(value) {
  return String(value ?? '')
    .normalize('NFD')
    .replace(/[\u0300-\u036f]/g, '')
    .toLowerCase()
    .trim()
}

function normalizeCondition(value) {
  const normalized = normalizeSearchValue(value)
  if (['nuevo', 'nueva', 'new', 'mint', 'm'].includes(normalized)) return 'NUEVO'
  if (['usado', 'used', 'very good', 'vg', 'vg+', 'vg++'].includes(normalized)) return 'USADO'
  return 'OTRO'
}
