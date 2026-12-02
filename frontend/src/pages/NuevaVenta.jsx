import { memo, useCallback, useEffect, useMemo, useRef, useState } from 'react'
import { useNavigate, useSearchParams } from 'react-router-dom'
import { api, resolveApiUrl } from '../api/sonograma'
import QRScanner from '../components/QRScanner'
import PricingScenarioSelector from '../components/PricingScenarioSelector'
import { applyProposedMarkup, isEligibleForAutomaticPricing } from '../utils/pricingScenarios'
import DacBranchSelect from '../components/DacBranchSelect'
import { getDacBranchId } from '../components/dacBranches'
import { CANALES_VENTA } from '../utils/canalesVenta'
import { parseQrPayload } from '../utils/qrPayload'

const DEPARTAMENTOS_FALLBACK = [
  'Artigas','Canelones','Cerro Largo','Colonia','Durazno','Flores','Florida',
  'Lavalleja','Maldonado','Montevideo','Paysandú','Río Negro','Rivera','Rocha',
  'Salto','San José','Soriano','Tacuarembó','Treinta y Tres',
]

const ESTADO_LABELS = {
  DISPONIBLE: 'Disponible',
  RESERVADO: 'Reservado',
  VENDIDO: 'Vendido',
  FUERA_STOCK: 'Fuera de stock',
  DESCONTINUADO: 'Descontinuado',
}

const DESCUENTOS = [0, 5, 10, 15, 20]

function money(valor) {
  return `$${Number(valor || 0).toLocaleString('es-UY', { maximumFractionDigits: 2 })}`
}

function toNumber(valor) {
  const n = Number(valor)
  return Number.isFinite(n) ? n : 0
}

function cantidadItem(item) {
  const n = Number(item?.cantidad)
  return Number.isFinite(n) && n > 0 ? n : 1
}

function copyIdOf(copy) {
  return copy?.copyId ?? copy?.id ?? null
}

function copySource(copy) {
  return copy?.sourceCustomerCode || copy?.normalizedSourceCustomerCode || 'Sin origen registrado'
}

function copyCondition(copy) {
  return copy?.condicionFisica || 'Sin condición registrada'
}

function copyPrice(copy, disco) {
  return copy?.precioVenta ?? disco?.precioVenta ?? null
}

function ResumenLinea({ label, value, strong, muted }) {
  return (
    <div className="flex items-center justify-between gap-3 text-sm">
      <span className={muted ? 'text-slate-400 dark:text-stone-500 line-through' : 'text-slate-500 dark:text-stone-400'}>{label}</span>
      <span className={`${strong ? 'text-base font-bold text-slate-900 dark:text-white' : muted ? 'text-slate-400 dark:text-stone-500 line-through' : 'font-semibold text-slate-700 dark:text-stone-200'} tabular-nums`}>
        {value}
      </span>
    </div>
  )
}

const DiscoDetallePanel = memo(function DiscoDetallePanel({ disco, onClose, onAgregar }) {
  if (!disco) return null
  const previews = disco.audioPreviews || []
  return (
    <aside className="fixed inset-y-0 right-0 z-50 w-full max-w-md bg-white dark:bg-stone-950 border-l border-slate-200 dark:border-stone-800 shadow-2xl overflow-y-auto">
      <div className="sticky top-0 bg-white/95 dark:bg-stone-950/95 backdrop-blur px-5 py-4 border-b border-slate-100 dark:border-stone-800 flex items-start justify-between gap-3">
        <div>
          <h2 className="font-bold text-slate-900 dark:text-white">{disco.artista || '—'}</h2>
          <p className="text-sm text-slate-500 dark:text-stone-400">{disco.album || '—'}</p>
        </div>
        <button onClick={onClose} className="text-slate-400 hover:text-slate-700 dark:hover:text-white">✕</button>
      </div>
      <div className="p-5 space-y-4">
        {disco.imagenUrl ? (
          <img src={resolveApiUrl(disco.imagenUrl)} alt={`${disco.artista} - ${disco.album}`} className="w-full max-w-56 mx-auto aspect-square rounded-xl object-cover bg-slate-100 dark:bg-stone-800" />
        ) : (
          <div className="w-full max-w-56 mx-auto aspect-square rounded-xl bg-slate-100 dark:bg-stone-800 flex items-center justify-center text-sm text-slate-400">Sin portada</div>
        )}
        <div className="grid grid-cols-2 gap-3">
          {[
            ['Código', disco.codigoInterno],
            ['Condición', disco.condicion],
            ['Stock', disco.availableCopyCount ?? disco.cantidadCopias ?? 0],
            ['Precio venta', disco.precioVenta ? money(disco.precioVenta) : null],
            ['Formato', disco.tipoDisco],
            ['Sello', disco.selloDiscografico],
          ].map(([label, value]) => (
            <div key={label} className="rounded-lg border border-slate-100 dark:border-stone-800 bg-slate-50 dark:bg-stone-900 px-3 py-2">
              <p className="text-[10px] uppercase tracking-wider text-slate-400 dark:text-stone-500">{label}</p>
              <p className="text-sm text-slate-700 dark:text-stone-300 truncate">{value || '—'}</p>
            </div>
          ))}
        </div>
        {(disco.previewUrl || previews.length > 0) && (
          <div className="space-y-2">
            <p className="text-[10px] uppercase tracking-wider text-slate-400 dark:text-stone-500">Audio</p>
            {disco.previewUrl && <audio controls src={resolveApiUrl(disco.previewUrl)} className="w-full h-9" />}
            {previews.map(p => (
              <audio key={p.id || p.audioUrl} controls src={resolveApiUrl(p.audioUrl)} className="w-full h-9" />
            ))}
          </div>
        )}
        <button onClick={() => onAgregar(disco)} className="btn-primary w-full">Agregar a venta</button>
      </div>
    </aside>
  )
})

export default function NuevaVenta() {
  const [searchParams] = useSearchParams()
  const navigate = useNavigate()
  const clienteDebounceRef = useRef(null)
  const discoDebounceRef = useRef(null)
  const discoAbortRef = useRef(null)
  const discoSearchSequenceRef = useRef(0)
  const scannerSessionRef = useRef(0)
  const carritoRef = useRef([])
  const discoCacheRef = useRef(new Map())
  const discoRequestCacheRef = useRef(new Map())

  const idDiscoParam = searchParams.get('idDisco')
  const qrParam = searchParams.get('qr')

  const [departamentos, setDepartamentos] = useState(DEPARTAMENTOS_FALLBACK)
  const [discosDisponibles, setDiscosDisponibles] = useState([])
  const [busquedaDisco, setBusquedaDisco] = useState('')
  const [buscandoDiscos, setBuscandoDiscos] = useState(false)
  const [errorBusquedaDisco, setErrorBusquedaDisco] = useState('')
  const [selectedCopyIds, setSelectedCopyIds] = useState({})
  const [carritoBase, setCarrito] = useState([])
  const [pricingScenario, setPricingScenario] = useState('before')
  const [pricingPreviews, setPricingPreviews] = useState({})
  const [pricingErrors, setPricingErrors] = useState({})
  const [pricingRetry, setPricingRetry] = useState(0)
  const pricingRequestsRef = useRef(new Map())

  // Keep original prices and acquisition-based previews independent of scenario switches.
  const carrito = useMemo(() => carritoBase.map(item => {
    const preview = pricingPreviews[item.disco?.idDisco]
    const row = preview?.rows[0]
    if (item.manualItem || item.manualPrice || !row || !isEligibleForAutomaticPricing(row)) return item
    const pricedRow = pricingScenario === 'after'
      ? applyProposedMarkup([row], preview.settings)[0]
      : row
    return { ...item, precioUnitario: Number(pricedRow.finalSalePriceUyu).toFixed(2) }
  }), [carritoBase, pricingPreviews, pricingScenario])

  const pricingIds = [...new Set(carritoBase
    .filter(item => !item.manualItem && !item.manualPrice && item.disco?.condicion !== 'USADO')
    .map(item => item.disco.idDisco))].join(',')
  const pricingPending = pricingIds.split(',').filter(Boolean).some(id => !pricingPreviews[id])

  useEffect(() => {
    const ids = pricingIds.split(',').filter(Boolean)
    ids.forEach(id => {
      if (pricingRequestsRef.current.has(id)) return
      const request = api.pricing.previewDisc(id)
        .then(preview => {
          if (!preview?.rows?.length) throw new Error('Vista previa no disponible')
          setPricingPreviews(prev => ({ ...prev, [id]: preview }))
        })
        .catch(() => setPricingErrors(prev => ({ ...prev, [id]: true })))
      pricingRequestsRef.current.set(id, request)
    })
  }, [pricingIds, pricingRetry])
  const [mostrarManual, setMostrarManual] = useState(false)
  const [manualForm, setManualForm] = useState({
    descripcion: '',
    artista: '',
    album: '',
    codigo: '',
    cantidad: '1',
    precioUnitario: '',
    clasificacionItem: '',
  })

  const [clienteSeleccionado, setClienteSeleccionado] = useState(null)
  const [busquedaCliente, setBusquedaCliente] = useState('')
  const [sugerenciasCliente, setSugerenciasCliente] = useState([])
  const [mostrarSugerencias, setMostrarSugerencias] = useState(false)
  const [direccionesCliente, setDireccionesCliente] = useState([])
  const [direccionSeleccionadaId, setDireccionSeleccionadaId] = useState('')
  const [direccionModo, setDireccionModo] = useState('NUEVA')

  const [canalVenta, setCanalVenta] = useState('LOCAL')
  const [tipoEntrega, setTipoEntrega] = useState('RETIRO')
  const [departamento, setDepartamento] = useState('')
  const [direccionEnvio, setDireccionEnvio] = useState('')
  const [sucursalesDac, setSucursalesDac] = useState([])
  const [sucursalDacId, setSucursalDacId] = useState('')
  const [sucursalDacCodigo, setSucursalDacCodigo] = useState('')
  const [sucursalDacNombre, setSucursalDacNombre] = useState('')
  const [sucursalDacDireccion, setSucursalDacDireccion] = useState('')
  const [cargandoSucursales, setCargandoSucursales] = useState(false)
  const [costoEnvio, setCostoEnvio] = useState('')
  const [descuentoPct, setDescuentoPct] = useState(0)
  const [medioPago, setMedioPago] = useState('')
  const [numeroRecibo, setNumeroRecibo] = useState('')
  const [observaciones, setObservaciones] = useState('')
  const [montoPagado, setMontoPagado] = useState('')

  const [errores, setErrores] = useState({})
  const [enviando, setEnviando] = useState(false)
  const [mostrarModalCliente, setMostrarModalCliente] = useState(false)
  const [discoDetalle, setDiscoDetalle] = useState(null)
  const [scannerOpen, setScannerOpen] = useState(false)
  const [ultimoRegistroEscaneado, setUltimoRegistroEscaneado] = useState(null)

  const obtenerDiscoPorId = useCallback(async (idDisco) => {
    const key = String(idDisco)
    const cached = discoCacheRef.current.get(key)
    if (cached) return cached
    const pending = discoRequestCacheRef.current.get(key)
    if (pending) return pending

    const request = api.discos.porId(idDisco)
      .then(disco => {
        discoCacheRef.current.set(key, disco)
        return disco
      })
      .finally(() => {
        discoRequestCacheRef.current.delete(key)
      })
    discoRequestCacheRef.current.set(key, request)
    return request
  }, [])

  useEffect(() => {
    carritoRef.current = carrito
  }, [carrito])

  useEffect(() => {
    api.envios.departamentosDac()
      .then(ds => ds.length && setDepartamentos(ds))
      .catch(() => setDepartamentos(DEPARTAMENTOS_FALLBACK))

  }, [])

  useEffect(() => {
    if (idDiscoParam) {
      obtenerDiscoPorId(idDiscoParam)
        .then(d => {
          const qrCopy = d.qrCopies?.find(copy => copy.codigoQr === qrParam)
          const qrMatchesCatalogRecord = qrParam && (qrCopy || d.codigoQr === qrParam)
          setCarrito([{
            uid: qrCopy ? `copy-${qrCopy.id}` : `disco-${d.idDisco}`,
            disco: d,
            precioUnitario: d.precioVenta ? String(Number(d.precioVenta)) : '',
            cantidad: '1',
            codigoQr: qrMatchesCatalogRecord ? qrParam : null,
            copyId: qrCopy?.id ?? null,
            copyNumber: qrCopy?.copyNumber ?? null,
            exactCopy: Boolean(qrCopy),
            manualItem: false,
          }])
        })
        .catch(() => setErrores({ disco: 'No se pudo cargar el disco del link' }))
    }
  }, [idDiscoParam, obtenerDiscoPorId, qrParam])

  useEffect(() => () => {
    clearTimeout(clienteDebounceRef.current)
    clearTimeout(discoDebounceRef.current)
    discoAbortRef.current?.abort()
  }, [])

  useEffect(() => {
    if (tipoEntrega !== 'ENVIO' || !departamento) return
    let cancelado = false
    api.envios.sucursalesDac(departamento)
      .then(data => { if (!cancelado) setSucursalesDac(data) })
      .catch(() => { if (!cancelado) setSucursalesDac([]) })
      .finally(() => { if (!cancelado) setCargandoSucursales(false) })
    return () => { cancelado = true }
  }, [departamento, tipoEntrega])

  const totales = useMemo(() => {
    const subtotal = carrito.reduce((s, item) => s + toNumber(item.precioUnitario) * cantidadItem(item), 0)
    const descuento = subtotal * descuentoPct / 100
    const base = subtotal - descuento
    const envio = tipoEntrega === 'ENVIO' ? toNumber(costoEnvio) : 0
    const totalFinal = base
    return { subtotal, descuento, base, envio, totalFinal }
  }, [carrito, descuentoPct, costoEnvio, tipoEntrega])

  const agregarAlCarrito = useCallback((d, codigoQr = null, physicalCopy = null) => {
    const copyId = copyIdOf(physicalCopy)
    const exactCopy = copyId != null
    const yaAgregado = exactCopy
      ? carritoRef.current.some(item => item.copyId === copyId)
      : codigoQr
        ? carritoRef.current.some(item => item.codigoQr === codigoQr)
        : carritoRef.current.some(item => item.disco?.idDisco === d.idDisco && !item.copyId)
    if (yaAgregado) return false
    const defaultPrice = copyPrice(physicalCopy, d)
    const nuevoItem = {
      uid: exactCopy ? `copy-${copyId}` : codigoQr ? `qr-${codigoQr}` : `disco-${d.idDisco}`,
      disco: d,
      precioUnitario: defaultPrice != null ? String(Number(defaultPrice)) : '',
      cantidad: '1',
      copyId,
      codigoQr: physicalCopy?.codigoQr || codigoQr,
      copyNumber: physicalCopy?.copyNumber ?? null,
      sourceCustomerCode: exactCopy ? copySource(physicalCopy) : null,
      condicionFisica: exactCopy ? copyCondition(physicalCopy) : null,
      exactCopy,
      manualItem: false,
    }
    carritoRef.current = [...carritoRef.current, nuevoItem]
    setCarrito(prev => [...prev, nuevoItem])
    setDiscoDetalle(null)
    return true
  }, [])

  function selectedCopyFor(disco) {
    const selectedId = selectedCopyIds[disco.idDisco]
    return disco.availableCopies?.find(copy => copy.copyId === selectedId) || null
  }

  function selectCopy(disco, copyId) {
    setSelectedCopyIds(prev => ({ ...prev, [disco.idDisco]: Number(copyId) }))
    setErrores(prev => ({ ...prev, disco: undefined }))
  }

  function agregarResultado(disco) {
    const copy = disco.requiresExactCopySelection ? selectedCopyFor(disco) : null
    if (disco.requiresExactCopySelection && !copy) {
      setErrores(prev => ({ ...prev, disco: 'Seleccioná una copia física antes de agregar el disco.' }))
      return false
    }
    if (!agregarAlCarrito(disco, copy?.codigoQr || null, copy)) {
      setErrores(prev => ({ ...prev, disco: 'Esta copia ya está en la venta.' }))
      return false
    }
    if (copy) {
      setSelectedCopyIds(prev => ({ ...prev, [disco.idDisco]: undefined }))
    }
    setErrores(prev => ({ ...prev, disco: undefined }))
    return true
  }

  const abrirScanner = useCallback(() => {
    scannerSessionRef.current += 1
    setErrores(prev => ({ ...prev, disco: undefined }))
    setScannerOpen(true)
  }, [])

  const cerrarScanner = useCallback(() => {
    scannerSessionRef.current += 1
    setScannerOpen(false)
  }, [])

  const procesarCodigoQr = useCallback(async (valor) => {
    const payload = parseQrPayload(valor)
    if (!payload) throw new Error('El QR no tiene un formato de venta válido.')

    const session = scannerSessionRef.current
    const disco = await obtenerDiscoPorId(payload.idDisco)
    if (session !== scannerSessionRef.current) return

    const copies = Array.isArray(disco.qrCopies) ? disco.qrCopies : []
    const copy = copies.find(item => item.codigoQr === payload.codigoQr)
    const legacyCopyMatches = !copy && disco.codigoQr === payload.codigoQr
    if (!copy && !legacyCopyMatches) throw new Error('El QR no pertenece al disco indicado.')
    if (copy && copy.estado !== 'DISPONIBLE') throw new Error('La copia escaneada ya no está disponible.')
    if (!['DISPONIBLE', 'RESERVADO'].includes(disco.estado)) {
      throw new Error(`"${disco.artista}" está ${ESTADO_LABELS[disco.estado]?.toLowerCase() || disco.estado}.`)
    }
    if (!agregarAlCarrito(disco, payload.codigoQr, copy)) throw new Error('Esta copia ya está en la venta.')
    setErrores(prev => ({ ...prev, disco: undefined }))

    setUltimoRegistroEscaneado({
      idDisco: disco.idDisco,
      artista: disco.artista,
      album: disco.album,
      codigoInterno: disco.codigoInterno,
    })
  }, [agregarAlCarrito, obtenerDiscoPorId])

  const manejarErrorQr = useCallback((error) => {
    setErrores(prev => ({ ...prev, disco: error?.message || 'No se pudo agregar el QR a la venta.' }))
  }, [])

  const cerrarDetalle = useCallback(() => setDiscoDetalle(null), [])

  function agregarManual() {
    const cantidad = Math.max(1, Number(manualForm.cantidad || 1))
    const precio = toNumber(manualForm.precioUnitario)
    const descripcion = manualForm.descripcion.trim()
      || [manualForm.artista, manualForm.album].map(v => v.trim()).filter(Boolean).join(' — ')
    if (!manualForm.clasificacionItem) {
      setErrores(prev => ({ ...prev, disco: 'Seleccioná si el ítem manual es nuevo o usado' }))
      return
    }
    if (!descripcion || precio <= 0) {
      setErrores(prev => ({ ...prev, disco: 'Completá descripción y precio del disco fuera de catálogo' }))
      return
    }
    setCarrito(prev => [...prev, {
      uid: `manual-${Date.now()}-${prev.length}`,
      manualItem: true,
      descripcion,
      artista: manualForm.artista.trim(),
      album: manualForm.album.trim(),
      codigo: manualForm.codigo.trim(),
      cantidad: String(cantidad),
      precioUnitario: String(precio),
      clasificacionItem: manualForm.clasificacionItem,
    }])
    setManualForm({ descripcion: '', artista: '', album: '', codigo: '', cantidad: '1', precioUnitario: '', clasificacionItem: '' })
    setMostrarManual(false)
    setErrores(prev => ({ ...prev, disco: undefined }))
  }

  function quitarDelCarrito(uid) {
    setCarrito(prev => prev.filter(item => item.uid !== uid))
  }

  function setPrecioItem(uid, valor) {
    setCarrito(prev => prev.map(item => item.uid === uid ? { ...item, precioUnitario: valor, manualPrice: true } : item))
  }

  function setCantidadCarrito(uid, valor) {
    setCarrito(prev => prev.map(item => item.uid === uid ? { ...item, cantidad: valor } : item))
  }

  function onBusquedaDiscoChange(e) {
    const q = e.target.value
    const trimmed = q.trim()
    setBusquedaDisco(q)
    clearTimeout(discoDebounceRef.current)
    discoAbortRef.current?.abort()
    discoAbortRef.current = null
    const sequence = ++discoSearchSequenceRef.current
    setErrorBusquedaDisco('')

    if (trimmed.length < 2) {
      setBuscandoDiscos(false)
      setDiscosDisponibles([])
      return
    }

    discoDebounceRef.current = setTimeout(async () => {
      const controller = new AbortController()
      discoAbortRef.current = controller
      if (sequence === discoSearchSequenceRef.current) setBuscandoDiscos(true)
      try {
        const results = await api.discos.buscarVenta(trimmed, 20, controller.signal)
        if (sequence === discoSearchSequenceRef.current) {
          const normalizedResults = Array.isArray(results) ? results : []
          const normalizedSource = trimmed.toUpperCase()
          const initialSelections = {}
          normalizedResults.forEach(result => {
            if (!result.requiresExactCopySelection) return
            const copies = Array.isArray(result.availableCopies) ? result.availableCopies : []
            const sourceMatches = copies.filter(copy => copy.normalizedSourceCustomerCode === normalizedSource)
            const preferred = copies.length === 1 ? copies[0] : sourceMatches.length === 1 ? sourceMatches[0] : null
            if (preferred) initialSelections[result.idDisco] = preferred.copyId
          })
          setSelectedCopyIds(initialSelections)
          setDiscosDisponibles(normalizedResults)
        }
      } catch (error) {
        if (error?.name !== 'AbortError' && sequence === discoSearchSequenceRef.current) {
          setErrorBusquedaDisco(error?.message || 'No se pudo buscar en el catálogo.')
          setDiscosDisponibles([])
        }
      } finally {
        if (sequence === discoSearchSequenceRef.current) setBuscandoDiscos(false)
      }
    }, 300)
  }

  function cambiarTipoEntrega(valor) {
    setTipoEntrega(valor)
    if (valor !== 'ENVIO') {
      setSucursalesDac([]); setSucursalDacId(''); setSucursalDacCodigo(''); setSucursalDacNombre(''); setSucursalDacDireccion(''); setCostoEnvio('')
    } else if (departamento) setCargandoSucursales(true)
  }

  function cambiarDepartamento(valor) {
    if (valor === departamento) return
    setDepartamento(valor)
    setSucursalesDac([]); setSucursalDacId(''); setSucursalDacCodigo(''); setSucursalDacNombre(''); setSucursalDacDireccion(''); setCostoEnvio('')
    setCargandoSucursales(Boolean(valor && tipoEntrega === 'ENVIO'))
  }

  function onBusquedaClienteChange(e) {
    const q = e.target.value
    setBusquedaCliente(q)
    setMostrarSugerencias(true)
    clearTimeout(clienteDebounceRef.current)
    if (!q.trim()) { setSugerenciasCliente([]); return }
    clienteDebounceRef.current = setTimeout(async () => {
      try { setSugerenciasCliente(await api.clientes.buscar(q.trim())) }
      catch { setSugerenciasCliente([]) }
    }, 300)
  }

  async function seleccionarCliente(c) {
    setClienteSeleccionado(c)
    setBusquedaCliente(''); setSugerenciasCliente([]); setMostrarSugerencias(false)
    setDireccionesCliente([]); setDireccionSeleccionadaId(''); setDireccionEnvio(''); setDireccionModo('NUEVA')
    const branchId = c.dacBranchId || (c.sucursalDacCodigo ? 'dac-' + c.sucursalDacCodigo : '')
    setDepartamento(c.departamento || '')
    setSucursalDacId(branchId)
    setSucursalDacCodigo(c.sucursalDacCodigo || (branchId.startsWith('dac-') ? branchId.slice(4) : ''))
    setSucursalDacNombre(c.dacBranchName || c.sucursalDac || '')
    setSucursalDacDireccion(c.dacBranchAddress || '')
    try {
      const dirs = await api.clientes.direcciones(c.idCliente)
      setDireccionesCliente(dirs)
      if (dirs.length > 0) aplicarDireccion(dirs[0])
      if (c.departamento) {
        setDepartamento(c.departamento)
        setSucursalDacId(branchId)
        setSucursalDacCodigo(c.sucursalDacCodigo || (branchId.startsWith('dac-') ? branchId.slice(4) : ''))
        setSucursalDacNombre(c.dacBranchName || c.sucursalDac || '')
        setSucursalDacDireccion(c.dacBranchAddress || '')
      }
    } catch { setDireccionesCliente([]) }
  }

  function aplicarDireccion(direccion) {
    setDireccionModo(direccion.idDireccion ? 'EXISTENTE' : 'NUEVA')
    setDireccionSeleccionadaId(direccion.idDireccion || '')
    setDireccionEnvio(direccion.direccion || '')
    if (direccion.departamento) cambiarDepartamento(direccion.departamento)
  }

  function nuevaDireccion() {
    setDireccionModo('NUEVA'); setDireccionSeleccionadaId(''); setDireccionEnvio('')
  }

  async function seleccionarSucursal(sucursal) {
    const codigo = sucursal?.codigo || ''
    setSucursalDacId(getDacBranchId(sucursal))
    setSucursalDacCodigo(codigo)
    setSucursalDacNombre(sucursal?.nombre || '')
    setSucursalDacDireccion(sucursal?.direccion || '')
    setCostoEnvio('')
    if (!codigo || !departamento) return
    try {
      const cotizacion = await api.envios.cotizarDac(departamento, codigo)
      setCostoEnvio(String(cotizacion.costoEstimado ?? ''))
      if (cotizacion.sucursalNombre) setSucursalDacNombre(cotizacion.sucursalNombre)
    } catch { setCostoEnvio('') }
  }

  function validar() {
    const e = {}
    if (pricingPending) e.disco = 'Esperá a que se carguen los precios de Stock.'
    if (carrito.length === 0) e.disco = 'Agregá al menos un disco'
    carrito.forEach(item => {
      if (!item.manualItem && !['DISPONIBLE', 'RESERVADO'].includes(item.disco.estado))
        e.disco = `"${item.disco.artista}" está ${ESTADO_LABELS[item.disco.estado]?.toLowerCase() || item.disco.estado}`
      if (item.manualItem && !item.clasificacionItem) e.disco = 'Seleccioná si el ítem manual es nuevo o usado'
      if (cantidadItem(item) <= 0) e.disco = 'La cantidad debe ser mayor a cero'
      if (toNumber(item.precioUnitario) <= 0) e.disco = 'Ingresá un precio válido para cada ítem'
    })
    if (!clienteSeleccionado) e.cliente = 'Seleccioná o registrá un cliente'
    if (totales.base <= 0) e.total = 'Ingresá un precio de venta válido'
    if (tipoEntrega === 'ENVIO') {
      if (!departamento) e.departamento = 'Seleccioná el departamento'
      if (!sucursalDacCodigo) e.sucursal = 'Seleccioná una sucursal DAC'
    }
    const montoP = montoPagado !== '' ? Number(montoPagado) : null
    if (montoP != null && montoP > totales.totalFinal) e.montoPagado = 'El monto pagado no puede superar el total'
    return e
  }

  async function handleSubmit(e) {
    e.preventDefault()
    const nuevosErrores = validar()
    if (Object.keys(nuevosErrores).length > 0) { setErrores(nuevosErrores); return }
    setErrores({})
    setEnviando(true)
    try {
      const montoP = montoPagado !== '' ? Number(montoPagado) : undefined
      await api.ventas.registrar({
        idCliente: clienteSeleccionado.idCliente,
        detalles: carrito.map(item => ({
          idDisco: item.disco?.idDisco,
          descripcion: item.manualItem ? item.descripcion : undefined,
          artista: item.manualItem ? item.artista : undefined,
          album: item.manualItem ? item.album : undefined,
          codigo: item.manualItem ? item.codigo : undefined,
          ...(item.codigoQr && { codigoQr: item.codigoQr }),
          ...(item.copyId && { copyId: item.copyId }),
          manualItem: Boolean(item.manualItem),
          clasificacionItem: item.manualItem ? item.clasificacionItem : undefined,
          cantidad: cantidadItem(item),
          precioUnitario: Number(toNumber(item.precioUnitario).toFixed(2)),
        })),
        descuentoPorcentaje: descuentoPct,
        canalVenta,
        total: Number(totales.base.toFixed(2)),
        costoEnvio: Number(totales.envio.toFixed(2)),
        tipoEntrega,
        medioPago: medioPago || null,
        numeroRecibo: numeroRecibo.trim() || null,
        observaciones: observaciones || null,
        montoPagado: montoP,
        ...(tipoEntrega === 'ENVIO' && {
          idDireccionCliente: direccionSeleccionadaId ? Number(direccionSeleccionadaId) : null,
          direccionEnvio: direccionEnvio.trim() || null,
          departamento,
          guardarNuevaDireccion: Boolean(direccionEnvio.trim()) && (direccionModo === 'NUEVA' || !direccionSeleccionadaId),
          sucursalDacCodigo: sucursalDacCodigo || null,
          sucursalDacNombre: sucursalDacNombre || null,
          dacBranchId: sucursalDacId || null,
          sucursalDacDireccion: sucursalDacDireccion || null,
        }),
      })
      navigate('/')
    } catch (err) {
      setErrores({ general: err.message })
    } finally {
      setEnviando(false)
    }
  }

  const carritoIds = new Set(carrito.filter(i => i.disco && !i.copyId).map(i => i.disco.idDisco))
  const carritoCopyIds = new Set(carrito.map(i => i.copyId).filter(Boolean))
  const discosParaMostrar = discosDisponibles.filter(d => d.requiresExactCopySelection
    ? d.availableCopies?.some(copy => !carritoCopyIds.has(copy.copyId))
    : !carritoIds.has(d.idDisco))

  return (
    <div className="max-w-3xl mx-auto px-4 sm:px-6 py-6 space-y-5">
      <div>
        <h1 className="text-xl font-bold text-slate-900 dark:text-white">Registrar nueva venta</h1>
        <p className="text-slate-400 dark:text-stone-500 text-sm mt-0.5">Agregá uno o más discos, elegí cliente y confirmá</p>
      </div>

      <form onSubmit={handleSubmit} className="space-y-5">

        {/* ── Discos ── */}
        <div className="card p-5 space-y-3">
          <h2 className="text-sm font-semibold text-slate-700 dark:text-stone-300 uppercase tracking-wider">Discos</h2>

          {!idDiscoParam && (
            <div className="flex flex-col gap-2 rounded-xl border border-[#7E9FA8]/25 bg-[#7E9FA8]/5 p-3 sm:flex-row sm:items-center sm:justify-between">
              <div>
                <p className="text-sm font-semibold text-slate-800 dark:text-stone-200">Carga rápida por QR</p>
                <p className="text-xs text-slate-500 dark:text-stone-400">Escaneá varias copias y agregalas a esta venta.</p>
              </div>
              <button type="button" onClick={abrirScanner} className="btn-primary w-full text-sm sm:w-auto">
                Escanear códigos QR
              </button>
            </div>
          )}

          {ultimoRegistroEscaneado && !scannerOpen && (
            <div className="rounded-xl border border-emerald-200 bg-emerald-50 px-3 py-2.5 dark:border-emerald-900/60 dark:bg-emerald-950/25">
              <p className="text-[10px] font-semibold uppercase tracking-wider text-emerald-700 dark:text-emerald-300">Último escaneado</p>
              <p className="mt-0.5 truncate text-sm font-semibold text-emerald-900 dark:text-emerald-100">
                {ultimoRegistroEscaneado.artista || 'Disco'}{ultimoRegistroEscaneado.album ? ` — ${ultimoRegistroEscaneado.album}` : ''}
              </p>
            </div>
          )}

          {carrito.length > 0 && (
            <p className="text-xs font-medium text-slate-500 dark:text-stone-400">
              {carrito.length} {carrito.length === 1 ? 'ítem' : 'ítems'} en la venta
            </p>
          )}

          {carrito.length > 0 && (
            <div className="space-y-2">
              {carrito.map(item => (
                <div key={item.uid} className="flex items-center gap-3 rounded-lg border border-slate-200 dark:border-stone-700 px-3 py-2.5">
                  {item.disco?.imagenUrl && (
                    <img src={resolveApiUrl(item.disco.imagenUrl)} alt="" className="w-9 h-9 rounded object-cover flex-shrink-0" />
                  )}
                  {!item.disco?.imagenUrl && item.manualItem && (
                    <div className="w-9 h-9 rounded bg-slate-100 dark:bg-stone-800 flex items-center justify-center text-[10px] text-slate-400 flex-shrink-0">Manual</div>
                  )}
                  <div className="flex-1 min-w-0">
                    <div className="font-semibold text-slate-900 dark:text-white text-sm truncate">
                      {item.manualItem ? item.descripcion : `${item.disco.artista} — ${item.disco.album}`}
                    </div>
                    <div className="text-xs text-slate-400 dark:text-stone-500 truncate">
                      {item.manualItem
                        ? [item.clasificacionItem && (item.clasificacionItem === 'NUEVO' ? 'Nuevo' : 'Usado'), item.codigo && `Código ${item.codigo}`, item.artista, item.album].filter(Boolean).join(' · ')
                        : item.exactCopy
                          ? [`Copia ${item.copyNumber}`, item.sourceCustomerCode, item.condicionFisica].filter(Boolean).join(' · ')
                          : item.disco.codigoInterno || ''}
                    </div>
                  </div>
                  <input
                    type="number"
                    min="1"
                    step="1"
                    value={item.cantidad}
                    onChange={e => setCantidadCarrito(item.uid, e.target.value)}
                    disabled={Boolean(item.exactCopy || item.codigoQr)}
                    className="input w-20 text-right tabular-nums"
                    placeholder="Cant."
                    aria-label={item.exactCopy || item.codigoQr ? 'Cantidad fija para copia exacta' : 'Cantidad'}
                  />
                  <input
                    type="number"
                    min="0"
                    step="0.01"
                    value={item.precioUnitario}
                    onChange={e => setPrecioItem(item.uid, e.target.value)}
                    className="input w-28 text-right tabular-nums"
                    placeholder="Precio"
                  />
                  {!idDiscoParam && (
                    <button type="button" onClick={() => quitarDelCarrito(item.uid)}
                      className="p-1 rounded text-slate-400 hover:text-red-500 transition-colors flex-shrink-0">
                      <svg className="w-4 h-4" fill="none" viewBox="0 0 24 24" stroke="currentColor" strokeWidth={2}>
                        <path strokeLinecap="round" strokeLinejoin="round" d="M6 18 18 6M6 6l12 12" />
                      </svg>
                    </button>
                  )}
                </div>
              ))}
            </div>
          )}

          <div className="space-y-2">
            <div className="flex flex-wrap items-center justify-between gap-3">
              {!idDiscoParam ? <button
                type="button"
                onClick={() => setMostrarManual(v => !v)}
                className="btn-secondary text-sm"
              >
                Agregar disco fuera de catálogo
              </button> : <span />}
              <PricingScenarioSelector value={pricingScenario} onChange={setPricingScenario} disabled={enviando} />
            </div>
            {pricingPending && (
              <p role="status" className="text-sm text-slate-500 dark:text-stone-400">
                {pricingIds.split(',').some(id => pricingErrors[id])
                  ? 'No se pudieron cargar los precios de Stock.'
                  : 'Cargando precios de Stock…'}
                {pricingIds.split(',').some(id => pricingErrors[id]) && (
                  <button type="button" className="ml-2 underline" onClick={() => {
                    Object.keys(pricingErrors).forEach(id => pricingRequestsRef.current.delete(id))
                    setPricingErrors({})
                    setPricingRetry(value => value + 1)
                  }}>Reintentar</button>
                )}
              </p>
            )}
              {mostrarManual && (
                <div className="rounded-lg border border-slate-200 dark:border-stone-700 bg-slate-50 dark:bg-stone-950 p-3 space-y-3">
                  <div className="grid sm:grid-cols-2 gap-3">
                    <input
                      value={manualForm.descripcion}
                      onChange={e => setManualForm(f => ({ ...f, descripcion: e.target.value }))}
                      className="input sm:col-span-2"
                      placeholder="Descripción"
                    />
                    <input
                      value={manualForm.artista}
                      onChange={e => setManualForm(f => ({ ...f, artista: e.target.value }))}
                      className="input"
                      placeholder="Artista"
                    />
                    <input
                      value={manualForm.album}
                      onChange={e => setManualForm(f => ({ ...f, album: e.target.value }))}
                      className="input"
                      placeholder="Título / álbum"
                    />
                    <input
                      value={manualForm.codigo}
                      onChange={e => setManualForm(f => ({ ...f, codigo: e.target.value }))}
                      className="input"
                      placeholder="Código o notas"
                    />
                    <label className="text-xs text-slate-500 dark:text-stone-400">
                      Tipo
                      <select
                        value={manualForm.clasificacionItem}
                        onChange={e => setManualForm(f => ({ ...f, clasificacionItem: e.target.value }))}
                        className="input mt-1 w-full"
                        aria-label="Tipo de ítem manual"
                      >
                        <option value="">Seleccionar tipo</option>
                        <option value="NUEVO">Nuevo</option>
                        <option value="USADO">Usado</option>
                      </select>
                    </label>
                    <div className="grid grid-cols-2 gap-3">
                      <input
                        type="number"
                        min="1"
                        step="1"
                        value={manualForm.cantidad}
                        onChange={e => setManualForm(f => ({ ...f, cantidad: e.target.value }))}
                        className="input"
                        placeholder="Cantidad"
                      />
                      <input
                        type="number"
                        min="0"
                        step="1"
                        value={manualForm.precioUnitario}
                        onChange={e => setManualForm(f => ({ ...f, precioUnitario: e.target.value }))}
                        className="input"
                        placeholder="Precio unitario"
                      />
                    </div>
                  </div>
                  <div className="flex justify-end gap-2">
                    <button type="button" onClick={() => setMostrarManual(false)} className="btn-secondary text-sm">Cancelar</button>
                    <button type="button" onClick={agregarManual} className="btn-primary text-sm">Agregar ítem</button>
                  </div>
                </div>
              )}
              {!idDiscoParam && <>
              <div className="relative">
                <svg className="absolute left-3 top-1/2 -translate-y-1/2 w-4 h-4 text-slate-400 dark:text-stone-500" fill="none" viewBox="0 0 24 24" stroke="currentColor" strokeWidth={2}>
                  <path strokeLinecap="round" strokeLinejoin="round" d="m21 21-5.197-5.197m0 0A7.5 7.5 0 1 0 5.196 5.196a7.5 7.5 0 0 0 10.607 10.607Z" />
                </svg>
                <input
                  value={busquedaDisco}
                  onChange={onBusquedaDiscoChange}
                  placeholder="Buscar disco disponible para agregar…"
                  className="input pl-9"
                />
              </div>
              <div className="space-y-1 max-h-52 overflow-y-auto">
                  {!busquedaDisco.trim() && (
                    <p className="text-slate-400 dark:text-stone-600 text-sm text-center py-3">Buscá por artista, título, código u origen</p>
                  )}
                  {busquedaDisco.trim().length === 1 && (
                    <p className="text-slate-400 dark:text-stone-600 text-sm text-center py-3">Ingresá al menos 2 caracteres.</p>
                  )}
                  {buscandoDiscos && (
                    <p role="status" className="text-slate-400 dark:text-stone-600 text-sm text-center py-3">Buscando discos…</p>
                  )}
                  {errorBusquedaDisco && (
                    <p role="alert" className="rounded-lg border border-red-200 bg-red-50 px-3 py-2 text-xs text-red-600 dark:border-red-800 dark:bg-red-900/20 dark:text-red-300">{errorBusquedaDisco}</p>
                  )}
                  {discosParaMostrar.map(d => {
                    const copies = Array.isArray(d.availableCopies) ? d.availableCopies : []
                    const selectedCopy = selectedCopyFor(d)
                    return (
                      <div key={d.idDisco}
                        className="w-full px-3 py-2.5 rounded-lg bg-slate-50 dark:bg-stone-950 border border-transparent hover:border-[#7E9FA8]/30 transition-all space-y-2">
                        <div className="flex items-center gap-3">
                          {d.imagenUrl && <img src={resolveApiUrl(d.imagenUrl)} alt="" className="w-8 h-8 rounded object-cover flex-shrink-0" />}
                          <div className="flex-1 min-w-0">
                            <div className="font-medium text-slate-800 dark:text-stone-200 text-sm truncate">{d.artista} — {d.album}</div>
                            <div className="text-xs text-slate-400 dark:text-stone-500">
                              {d.codigoInterno && `${d.codigoInterno} · `}{d.anio && `${d.anio} · `}{d.precioVenta ? money(d.precioVenta) : '—'}
                              {d.availableCopyCount != null && ` · ${d.availableCopyCount} ${d.availableCopyCount === 1 ? 'copia disponible' : 'copias disponibles'}`}
                            </div>
                          </div>
                          <button type="button" onClick={() => setDiscoDetalle(d)} className="text-xs text-slate-500 dark:text-stone-400 hover:text-slate-900 dark:hover:text-white font-medium flex-shrink-0">Ver</button>
                          <button type="button" onClick={() => agregarResultado(d)} className="text-xs text-[#5C7D87] dark:text-[#7E9FA8] font-medium flex-shrink-0">+ Agregar</button>
                        </div>
                        {d.requiresExactCopySelection && copies.length > 0 && (
                          <div className="border-t border-slate-200/70 dark:border-stone-800 pt-2 space-y-2">
                            {copies.length < 5 ? (
                              <div role="group" aria-label={`Copias disponibles de ${d.artista} — ${d.album}`} className="grid gap-1.5 sm:grid-cols-2">
                                {copies.map(copy => {
                                  const selected = selectedCopy?.copyId === copy.copyId
                                  const alreadyAdded = carritoCopyIds.has(copy.copyId)
                                  return (
                                    <button key={copy.copyId} type="button" disabled={alreadyAdded}
                                      aria-pressed={selected}
                                      onClick={() => selectCopy(d, copy.copyId)}
                                      className={`rounded-lg border px-2.5 py-2 text-left text-xs transition-colors ${selected ? 'border-[#5C7D87] bg-[#7E9FA8]/15 text-slate-900 dark:text-white' : 'border-slate-200 dark:border-stone-700 text-slate-600 dark:text-stone-300'} disabled:opacity-40`}>
                                      <span className="block font-semibold">Copia {copy.copyNumber}{alreadyAdded ? ' · En la venta' : ''}</span>
                                      <span className="block truncate">{copySource(copy)} · {copyCondition(copy)} · {copyPrice(copy, d) != null ? money(copyPrice(copy, d)) : 'Sin precio registrado'}</span>
                                    </button>
                                  )
                                })}
                              </div>
                            ) : (
                              <select aria-label={`Seleccionar copia de ${d.artista} — ${d.album}`}
                                className="input w-full text-sm"
                                value={selectedCopy?.copyId || ''}
                                onChange={event => selectCopy(d, event.target.value)}>
                                <option value="">Seleccionar copia física</option>
                                {copies.map(copy => (
                                  <option key={copy.copyId} value={copy.copyId} disabled={carritoCopyIds.has(copy.copyId)}>
                                    Copia {copy.copyNumber} · {copySource(copy)} · {copyCondition(copy)} · {copyPrice(copy, d) != null ? money(copyPrice(copy, d)) : 'Sin precio registrado'}
                                  </option>
                                ))}
                              </select>
                            )}
                            {selectedCopy && (
                              <p className="text-xs font-medium text-[#5C7D87] dark:text-[#7E9FA8]">
                                Seleccionada: Copia {selectedCopy.copyNumber} · {copySource(selectedCopy)} · {copyCondition(selectedCopy)} · {copyPrice(selectedCopy, d) != null ? money(copyPrice(selectedCopy, d)) : 'Sin precio registrado'}
                              </p>
                            )}
                          </div>
                        )}
                      </div>
                    )
                  })}
                  {!buscandoDiscos && !errorBusquedaDisco && busquedaDisco.trim().length >= 2 && discosParaMostrar.length === 0 && (
                    <p className="text-slate-400 dark:text-stone-600 text-sm text-center py-3">Sin resultados disponibles</p>
                  )}
              </div>
              </>}
            </div>

          {errores.disco && <p className="text-red-500 text-xs mt-1">{errores.disco}</p>}
        </div>

        {/* ── Cliente ── */}
        <div className="card p-5 space-y-3">
          <h2 className="text-sm font-semibold text-slate-700 dark:text-stone-300 uppercase tracking-wider">Cliente</h2>
          {clienteSeleccionado ? (
            <div className="flex items-center justify-between bg-slate-50 dark:bg-stone-950 border border-slate-200 dark:border-stone-700 rounded-lg px-4 py-3">
              <div>
                <div className="font-semibold text-slate-900 dark:text-white text-sm">{clienteSeleccionado.nombre} {clienteSeleccionado.apellido}</div>
                <div className="text-xs text-slate-400 dark:text-stone-500 mt-0.5">
                  {[clienteSeleccionado.cedula && `CI ${clienteSeleccionado.cedula}`, clienteSeleccionado.telefono, clienteSeleccionado.instagramUsuario].filter(Boolean).join(' · ') || 'Cliente seleccionado'}
                </div>
              </div>
              <button type="button" onClick={() => setClienteSeleccionado(null)} className="text-xs text-slate-400 hover:text-red-500 transition-colors">Cambiar</button>
            </div>
          ) : (
            <div className="space-y-2">
              <div className="relative">
                <input value={busquedaCliente} onChange={onBusquedaClienteChange} onFocus={() => setMostrarSugerencias(true)}
                  placeholder="Buscar por nombre, cédula, Instagram, teléfono o dirección…" className="input" autoComplete="off" />
                {mostrarSugerencias && sugerenciasCliente.length > 0 && (
                  <div className="absolute z-10 w-full mt-1 bg-white dark:bg-stone-900 border border-slate-200 dark:border-stone-700 rounded-xl shadow-lg overflow-hidden">
                    {sugerenciasCliente.map(c => (
                      <button key={c.idCliente} type="button" onClick={() => seleccionarCliente(c)}
                        className="w-full text-left px-4 py-2.5 hover:bg-slate-50 dark:hover:bg-stone-800 transition-colors">
                        <div className="font-medium text-slate-800 dark:text-stone-200 text-sm">{c.nombre} {c.apellido}</div>
                        <div className="text-xs text-slate-400 dark:text-stone-500">
                          {[c.cedula && `CI ${c.cedula}`, c.instagramUsuario, c.direccion].filter(Boolean).join(' · ') || 'Sin datos adicionales'}
                        </div>
                      </button>
                    ))}
                  </div>
                )}
              </div>
              <button type="button" onClick={() => setMostrarModalCliente(true)} className="text-xs text-[#5C7D87] dark:text-[#7E9FA8] hover:underline">
                + Nuevo cliente
              </button>
            </div>
          )}
          {errores.cliente && <p className="text-red-500 text-xs mt-1">{errores.cliente}</p>}
        </div>

        {/* ── Entrega y costos ── */}
        <div className="card p-5 space-y-4">
          <h2 className="text-sm font-semibold text-slate-700 dark:text-stone-300 uppercase tracking-wider">Entrega y costos</h2>

          <div className="grid grid-cols-2 gap-4">
            <div>
              <label htmlFor="canal-venta" className="block text-xs font-semibold text-slate-500 dark:text-stone-500 uppercase tracking-wider mb-1.5">Canal</label>
              <select id="canal-venta" value={canalVenta} onChange={e => setCanalVenta(e.target.value)} className="input">
                {Object.entries(CANALES_VENTA).map(([valor, etiqueta]) => (
                  <option key={valor} value={valor}>{etiqueta}</option>
                ))}
              </select>
            </div>
            <div>
              <label className="block text-xs font-semibold text-slate-500 dark:text-stone-500 uppercase tracking-wider mb-1.5">Entrega</label>
              <select value={tipoEntrega} onChange={e => cambiarTipoEntrega(e.target.value)} className="input">
                <option value="RETIRO">Retiro</option>
                <option value="ENVIO">Envío DAC</option>
              </select>
            </div>
          </div>

          {tipoEntrega === 'ENVIO' && (
            <div className="space-y-4 pt-1">
              {clienteSeleccionado && direccionesCliente.length > 0 && (
                <div>
                  <p className="text-xs font-semibold text-slate-500 dark:text-stone-500 uppercase tracking-wider mb-2">Direcciones anteriores</p>
                  <div className="flex flex-wrap gap-2">
                    {direccionesCliente.map((d, i) => (
                      <button key={d.idDireccion || i} type="button" onClick={() => aplicarDireccion(d)}
                        className={`text-xs px-3 py-2 rounded-lg border transition-colors ${
                          direccionSeleccionadaId === (d.idDireccion || '')
                            ? 'border-[#7E9FA8] bg-[#7E9FA8]/10 text-[#5C7D87] dark:text-[#7E9FA8]'
                            : 'border-slate-200 dark:border-stone-700 text-slate-500 dark:text-stone-400 hover:bg-slate-50 dark:hover:bg-stone-800'
                        }`}>
                        {d.direccion}{d.departamento ? `, ${d.departamento}` : ''}
                      </button>
                    ))}
                    <button type="button" onClick={nuevaDireccion} className="text-xs px-3 py-2 rounded-lg bg-slate-100 dark:bg-stone-800 text-slate-600 dark:text-stone-300">
                      Nueva dirección
                    </button>
                  </div>
                </div>
              )}

              {!clienteSeleccionado && (
                <p className="text-slate-400 dark:text-stone-600 text-sm">Seleccioná un cliente para ver direcciones usadas anteriormente.</p>
              )}

              <div className="grid grid-cols-1 sm:grid-cols-2 gap-4">
                <div>
                  <label className="block text-xs font-semibold text-slate-500 dark:text-stone-500 uppercase tracking-wider mb-1.5">
                    Dirección {direccionModo === 'NUEVA' ? 'nueva opcional' : 'seleccionada'}
                  </label>
                  <input value={direccionEnvio}
                    onChange={e => { setDireccionEnvio(e.target.value); setDireccionModo('NUEVA'); setDireccionSeleccionadaId('') }}
                    placeholder="Calle y número (opcional)..." className="input" />
                  {errores.direccionEnvio && <p className="text-red-500 text-xs mt-1">{errores.direccionEnvio}</p>}
                </div>
                <div>
                  <label className="block text-xs font-semibold text-slate-500 dark:text-stone-500 uppercase tracking-wider mb-1.5">Departamento</label>
                  <select value={departamento} onChange={e => cambiarDepartamento(e.target.value)} className="input">
                    <option value="">Seleccioná departamento...</option>
                    {departamentos.map(d => <option key={d} value={d}>{d}</option>)}
                  </select>
                  {errores.departamento && <p className="text-red-500 text-xs mt-1">{errores.departamento}</p>}
                </div>
              </div>

              <div>
                <label className="block text-xs font-semibold text-slate-500 dark:text-stone-500 uppercase tracking-wider mb-1.5">Sucursal DAC</label>
                <DacBranchSelect
                  department={departamento}
                  value={sucursalDacId}
                  onChange={seleccionarSucursal}
                  disabled={cargandoSucursales}
                  error={errores.sucursal}
                />
                {departamento && !cargandoSucursales && sucursalesDac.length === 0 && (
                  <p className="text-amber-600 dark:text-amber-400 text-xs mt-1">No hay sucursales DAC cargadas para este departamento.</p>
                )}
              </div>
            </div>
          )}

          <div className="grid grid-cols-2 sm:grid-cols-4 gap-4">
            <div>
              <label className="block text-xs font-semibold text-slate-500 dark:text-stone-500 uppercase tracking-wider mb-1.5">Descuento</label>
              <select value={descuentoPct} onChange={e => setDescuentoPct(Number(e.target.value))} className="input">
                {DESCUENTOS.map(d => <option key={d} value={d}>{d}%</option>)}
              </select>
            </div>
            <div>
              <label className="block text-xs font-semibold text-slate-500 dark:text-stone-500 uppercase tracking-wider mb-1.5">Método de pago</label>
              <select value={medioPago} onChange={e => setMedioPago(e.target.value)} className="input">
                <option value="">Sin definir</option>
                <option value="EFECTIVO">Efectivo</option>
                <option value="TRANSFERENCIA">Transferencia</option>
                <option value="MERCADOPAGO">Mercado Pago</option>
                <option value="TARJETA">Tarjeta</option>
                <option value="OTRO">Otro</option>
              </select>
            </div>
            <div>
              <label className="block text-xs font-semibold text-slate-500 dark:text-stone-500 uppercase tracking-wider mb-1.5">Número de recibo</label>
              <input value={numeroRecibo} onChange={e => setNumeroRecibo(e.target.value)} className="input" placeholder="Ingresá el número" />
            </div>
            <div>
              <label className="block text-xs font-semibold text-slate-500 dark:text-stone-500 uppercase tracking-wider mb-1.5">Monto pagado</label>
              <input type="number" step="0.01" min="0" value={montoPagado} onChange={e => setMontoPagado(e.target.value)}
                placeholder={money(totales.totalFinal)} className="input" />
              {errores.montoPagado && <p className="text-red-500 text-xs mt-1">{errores.montoPagado}</p>}
            </div>
          </div>

          <div className="rounded-lg bg-slate-50 dark:bg-stone-950 border border-slate-100 dark:border-stone-800 p-4 space-y-2">
            {carrito.length > 1 && <ResumenLinea label="Subtotal discos" value={money(totales.subtotal)} />}
            {descuentoPct > 0 && <ResumenLinea label={`Descuento ${descuentoPct}%`} value={`-${money(totales.descuento)}`} />}
            <ResumenLinea label="Precio neto" value={money(totales.base)} />
            {tipoEntrega === 'ENVIO' && <ResumenLinea label="Costo de envío: lo paga el cliente al retirar" value={money(totales.envio)} />}
            <div className="border-t border-slate-200 dark:border-stone-800 pt-2">
              <ResumenLinea label="Total venta" value={money(totales.totalFinal)} strong />
            </div>
          </div>
          {errores.total && <p className="text-red-500 text-xs">{errores.total}</p>}

          <div>
            <label className="block text-xs font-semibold text-slate-500 dark:text-stone-500 uppercase tracking-wider mb-1.5">Observaciones</label>
            <textarea value={observaciones} onChange={e => setObservaciones(e.target.value)}
              placeholder="Notas opcionales..." rows={2} className="input resize-none" />
          </div>
        </div>

        {errores.general && (
          <div className="bg-red-50 dark:bg-red-900/20 border border-red-200 dark:border-red-800 text-red-600 dark:text-red-300 text-sm rounded-xl px-4 py-3">
            {errores.general}
          </div>
        )}

        <div className="flex gap-3">
          <button type="button" onClick={() => navigate('/')} className="btn-secondary flex-1">Cancelar</button>
          <button type="submit" disabled={enviando || pricingPending} className="btn-primary flex-1">
            {enviando ? 'Registrando...' : 'Confirmar venta'}
          </button>
        </div>
      </form>

      {mostrarModalCliente && (
        <NuevoClienteModal
          onCerrar={() => setMostrarModalCliente(false)}
          onCreado={(c) => { seleccionarCliente(c); setMostrarModalCliente(false) }}
        />
      )}
      <DiscoDetallePanel
        disco={discoDetalle}
        onClose={cerrarDetalle}
        onAgregar={agregarResultado}
      />
      {scannerOpen && (
        <QRScanner
          open={scannerOpen}
          onScan={procesarCodigoQr}
          onScanError={manejarErrorQr}
          onClose={cerrarScanner}
          lastScannedRecord={ultimoRegistroEscaneado}
        />
      )}
    </div>
  )
}

function NuevoClienteModal({ onCerrar, onCreado }) {
  const [form, setForm] = useState({
    nombre: '', apellido: '', cedula: '', telefono: '',
    instagramUsuario: '', email: '', direccion: '', departamento: '',
    dacBranchId: '', dacBranchName: '', dacBranchAddress: '', observaciones: ''
  })
  const [error, setError] = useState('')
  const [cargando, setCargando] = useState(false)

  function set(field, value) { setForm(f => ({ ...f, [field]: value })) }

  async function handleSubmit(e) {
    e.preventDefault()
    if (!form.nombre.trim()) { setError('El nombre es obligatorio'); return }
    setError('')
    setCargando(true)
    try {
      onCreado(await api.clientes.crear({
        ...form,
        sucursalDac: form.dacBranchName || null,
        dacBranchId: form.dacBranchId || null,
        dacBranchName: form.dacBranchName || null,
        dacBranchAddress: form.dacBranchAddress || null,
      }))
    }
    catch (err) { setError(err.message) }
    finally { setCargando(false) }
  }

  return (
    <div className="fixed inset-0 bg-black/60 backdrop-blur-sm flex items-center justify-center z-50 px-4 py-6 overflow-y-auto" onClick={onCerrar}>
      <div className="bg-white dark:bg-stone-900 rounded-2xl shadow-2xl border border-slate-200 dark:border-stone-700 w-full max-w-md my-auto" onClick={e => e.stopPropagation()}>
        <div className="flex items-center justify-between px-6 py-4 border-b border-slate-100 dark:border-stone-800">
          <h2 className="font-bold text-slate-900 dark:text-white text-base">Nuevo cliente</h2>
          <button onClick={onCerrar} className="p-1.5 rounded-lg text-slate-400 hover:text-slate-600 dark:hover:text-white hover:bg-slate-100 dark:hover:bg-stone-800 transition-colors">
            <svg className="w-5 h-5" fill="none" viewBox="0 0 24 24" stroke="currentColor" strokeWidth={2}>
              <path strokeLinecap="round" strokeLinejoin="round" d="M6 18 18 6M6 6l12 12" />
            </svg>
          </button>
        </div>
        <form onSubmit={handleSubmit} className="px-6 py-5 space-y-4">
          <div className="grid grid-cols-2 gap-4">
            <div>
              <label className="block text-xs font-semibold text-slate-500 dark:text-stone-500 uppercase tracking-wider mb-1.5">Nombre <span className="text-red-400">*</span></label>
              <input value={form.nombre} onChange={e => set('nombre', e.target.value)} className="input" placeholder="Martín" />
            </div>
            <div>
              <label className="block text-xs font-semibold text-slate-500 dark:text-stone-500 uppercase tracking-wider mb-1.5">Apellido</label>
              <input value={form.apellido} onChange={e => set('apellido', e.target.value)} className="input" placeholder="Rodríguez" />
            </div>
          </div>
          <div className="grid grid-cols-2 gap-4">
            <div>
              <label className="block text-xs font-semibold text-slate-500 dark:text-stone-500 uppercase tracking-wider mb-1.5">Cédula</label>
              <input value={form.cedula} onChange={e => set('cedula', e.target.value)} className="input" placeholder="41234567" />
            </div>
            <div>
              <label className="block text-xs font-semibold text-slate-500 dark:text-stone-500 uppercase tracking-wider mb-1.5">Teléfono</label>
              <input value={form.telefono} onChange={e => set('telefono', e.target.value)} className="input" placeholder="099111222" />
            </div>
          </div>
          <div className="grid grid-cols-2 gap-4">
            <div>
              <label className="block text-xs font-semibold text-slate-500 dark:text-stone-500 uppercase tracking-wider mb-1.5">Instagram</label>
              <input value={form.instagramUsuario} onChange={e => set('instagramUsuario', e.target.value)} className="input" placeholder="@usuario" />
            </div>
            <div>
              <label className="block text-xs font-semibold text-slate-500 dark:text-stone-500 uppercase tracking-wider mb-1.5">Email</label>
              <input value={form.email} onChange={e => set('email', e.target.value)} className="input" placeholder="mail@gmail.com" type="email" />
            </div>
          </div>
          <div>
            <label className="block text-xs font-semibold text-slate-500 dark:text-stone-500 uppercase tracking-wider mb-1.5">Dirección</label>
            <input value={form.direccion} onChange={e => set('direccion', e.target.value)} className="input" placeholder="Av. 18 de Julio 1234, Montevideo" />
          </div>
          <div>
            <label className="block text-xs font-semibold text-slate-500 dark:text-stone-500 uppercase tracking-wider mb-1.5">Departamento</label>
            <select value={form.departamento} onChange={e => setForm(prev => ({
              ...prev,
              departamento: e.target.value,
              dacBranchId: '',
              dacBranchName: '',
              dacBranchAddress: '',
            }))} className="input">
              <option value="">— Sin especificar —</option>
              {DEPARTAMENTOS_FALLBACK.map(d => <option key={d} value={d}>{d}</option>)}
            </select>
          </div>
          <div>
            <label className="block text-xs font-semibold text-slate-500 dark:text-stone-500 uppercase tracking-wider mb-1.5">Sucursal DAC</label>
            <DacBranchSelect
              department={form.departamento}
              value={form.dacBranchId}
              onChange={branch => setForm(prev => ({
                ...prev,
                dacBranchId: getDacBranchId(branch),
                dacBranchName: branch?.nombre || '',
                dacBranchAddress: branch?.direccion || '',
              }))}
            />
          </div>
          <div>
            <label className="block text-xs font-semibold text-slate-500 dark:text-stone-500 uppercase tracking-wider mb-1.5">Observaciones</label>
            <input value={form.observaciones} onChange={e => set('observaciones', e.target.value)} className="input" placeholder="Notas opcionales..." />
          </div>
          {error && <div className="bg-red-50 dark:bg-red-900/20 border border-red-200 dark:border-red-800 text-red-600 dark:text-red-300 text-sm rounded-lg px-4 py-3">{error}</div>}
          <div className="flex gap-3 pt-1">
            <button type="button" onClick={onCerrar} className="btn-secondary flex-1">Cancelar</button>
            <button type="submit" disabled={cargando} className="btn-primary flex-1">{cargando ? 'Guardando...' : 'Crear cliente'}</button>
          </div>
        </form>
      </div>
    </div>
  )
}
