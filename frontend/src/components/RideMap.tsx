import L from 'leaflet';
import 'leaflet/dist/leaflet.css';
import { useEffect } from 'react';
import { MapContainer, Marker, Polyline, TileLayer, Tooltip, useMap, useMapEvents } from 'react-leaflet';
import { USC_CENTER } from '../api/places';
import type { Place, Ride } from '../api/types';
import { timeLabel } from '../format';

// OpenStreetMap's standard tiles. Set VITE_TILE_URL to use another provider.
const TILE_URL = (import.meta.env.VITE_TILE_URL as string | undefined) || 'https://tile.openstreetmap.org/{z}/{x}/{y}.png';

const carPin = (label: string, active: boolean) =>
  L.divIcon({
    className: '',
    html: `<div class="map-pin${active ? ' active' : ''}"><span class="map-pin-label">${label}</span><div class="map-pin-head"><svg width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="white" stroke-width="2.4" stroke-linecap="round" stroke-linejoin="round"><path d="M5 17h14v-5l-2-5H7l-2 5z"/><path d="M5 12h14"/></svg></div></div>`,
    iconSize: [40, 56],
    iconAnchor: [20, 54],
  });

const dot = (kind: 'pickup' | 'destination') =>
  L.divIcon({ className: '', html: `<div class="user-dot ${kind}"></div>`, iconSize: [22, 22], iconAnchor: [11, 11] });

const endPin = L.divIcon({ className: '', html: '<div class="end-pin"></div>', iconSize: [18, 18], iconAnchor: [9, 9] });

function ClickHandler({ onClick }: { onClick?: (lat: number, lng: number) => void }) {
  useMapEvents({ click: (e) => onClick?.(e.latlng.lat, e.latlng.lng) });
  return null;
}

function FitSelected({ ride }: { ride: Ride | null }) {
  const map = useMap();
  useEffect(() => {
    if (ride) {
      map.flyToBounds(
        L.latLngBounds([ride.pickup.lat, ride.pickup.lng], [ride.destination.lat, ride.destination.lng]),
        { padding: [120, 120], duration: 0.6, maxZoom: 14 },
      );
    }
  }, [ride, map]);
  return null;
}

interface Props {
  rides: Ride[];
  selected: Ride | null;
  onSelect?: (ride: Ride) => void;
  pickup?: Place | null;
  destination?: Place | null;
  onMapClick?: (lat: number, lng: number) => void;
  interactive?: boolean;
  zoom?: number;
}

export function RideMap({ rides, selected, onSelect, pickup, destination, onMapClick, interactive = true, zoom = 13 }: Props) {
  return (
    <MapContainer
      center={USC_CENTER}
      zoom={zoom}
      className="leaflet-map"
      zoomControl={interactive}
      dragging={interactive}
      scrollWheelZoom={interactive}
      doubleClickZoom={interactive}
      attributionControl={interactive}
    >
      <TileLayer
        url={TILE_URL}
        maxZoom={19}
        attribution='&copy; <a href="https://www.openstreetmap.org/copyright">OpenStreetMap</a> contributors'
      />
      <ClickHandler onClick={onMapClick} />
      <FitSelected ride={selected} />
      {rides.map((r) => (
        <Marker
          key={r.id}
          position={[r.pickup.lat, r.pickup.lng]}
          icon={carPin(timeLabel(r.departure), selected?.id === r.id)}
          eventHandlers={{ click: () => onSelect?.(r) }}
          zIndexOffset={selected?.id === r.id ? 1000 : 0}
        />
      ))}
      {selected && (
        <>
          <Polyline
            positions={[[selected.pickup.lat, selected.pickup.lng], [selected.destination.lat, selected.destination.lng]]}
            pathOptions={{ color: '#990000', weight: 4, dashArray: '8 8', opacity: 0.85 }}
          />
          <Marker position={[selected.destination.lat, selected.destination.lng]} icon={endPin}>
            <Tooltip direction="top" offset={[0, -8]} permanent>{selected.destination.name}</Tooltip>
          </Marker>
          {!rides.some((r) => r.id === selected.id) && (
            <Marker position={[selected.pickup.lat, selected.pickup.lng]} icon={carPin(timeLabel(selected.departure), true)} />
          )}
        </>
      )}
      {pickup && (
        <Marker position={[pickup.lat, pickup.lng]} icon={dot('pickup')}>
          <Tooltip direction="right" offset={[10, 0]}>Your pickup</Tooltip>
        </Marker>
      )}
      {destination && (
        <Marker position={[destination.lat, destination.lng]} icon={dot('destination')}>
          <Tooltip direction="right" offset={[10, 0]}>Your drop-off</Tooltip>
        </Marker>
      )}
    </MapContainer>
  );
}
