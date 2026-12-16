import { insertRow, listRows } from "@/services/crud";
import type {
  Crop,
  Equipment,
  InventoryItem,
  Irrigation,
  Notification,
  Task,
} from "@/lib/types";
import type { Farm } from "@/lib/farm-context";

type DraftNotification = {
  title: string;
  body: string;
  severity: "info" | "warning" | "critical";
};

function toLocalDateStr(d = new Date()): string {
  const y = d.getFullYear();
  const m = String(d.getMonth() + 1).padStart(2, "0");
  const day = String(d.getDate()).padStart(2, "0");
  return `${y}-${m}-${day}`;
}

function daysBetween(targetDateStr: string): number {
  const target = new Date(targetDateStr);
  target.setHours(0, 0, 0, 0);
  const today = new Date();
  today.setHours(0, 0, 0, 0);
  return Math.round((target.getTime() - today.getTime()) / 86400000);
}

let syncInFlight: Promise<number> | null = null;

export function syncFarmNotifications(farms: Farm[]): Promise<number> {
  if (syncInFlight) return syncInFlight;
  syncInFlight = runSyncFarmNotifications(farms).finally(() => {
    syncInFlight = null;
  });
  return syncInFlight;
}

async function runSyncFarmNotifications(farms: Farm[]): Promise<number> {
  const [existing, inventory, irrigations, tasks, equipment, crops] =
    await Promise.all([
      listRows<Notification>("notifications", { orderBy: "created_at" }).catch(() => [] as Notification[]),
      listRows<InventoryItem>("inventory_items").catch(() => [] as InventoryItem[]),
      listRows<Irrigation>("irrigation_schedules", { orderBy: "scheduled_at" }).catch(() => [] as Irrigation[]),
      listRows<Task>("tasks").catch(() => [] as Task[]),
      listRows<Equipment>("equipment").catch(() => [] as Equipment[]),
      listRows<Crop>("crops").catch(() => [] as Crop[]),
    ]);

  const todayDateStr = toLocalDateStr();
  const existingKeys = new Set(
    existing
      .filter((n) => !n.is_read || String(n.created_at ?? "").slice(0, 10) === todayDateStr)
      .map((n) => `${n.title}::${n.body ?? ""}`),
  );

  const drafts: DraftNotification[] = [];

  // 1. Inventory: low stock & expiry
  for (const item of inventory) {
    const qty = Number(item.quantity);
    const reorder = Number(item.reorder_level);
    if (qty <= 0) {
      drafts.push({
        title: `Out of stock: ${item.name}`,
        body: `${item.name} is out of stock (0 ${item.unit}). Please restock immediately.`,
        severity: "critical",
      });
    } else if (qty <= reorder) {
      drafts.push({
        title: `Low stock: ${item.name}`,
        body: `${item.name} is running low (${qty} ${item.unit} remaining, reorder level ${reorder}).`,
        severity: "warning",
      });
    }

    if (item.expiry_date) {
      const days = daysBetween(item.expiry_date);
      if (days < 0) {
        drafts.push({
          title: `Expired item: ${item.name}`,
          body: `${item.name} expired ${Math.abs(days)} day(s) ago on ${item.expiry_date.slice(0, 10)}.`,
          severity: "critical",
        });
      } else if (days <= 14) {
        drafts.push({
          title: `Expiring soon: ${item.name}`,
          body: `${item.name} expires in ${days} day(s) on ${item.expiry_date.slice(0, 10)}.`,
          severity: "warning",
        });
      }
    }
  }

  // 2. Irrigation: due soon or overdue (for upcoming status)
  const now = Date.now();
  for (const irr of irrigations) {
    if (irr.status !== "upcoming") continue;
    const schedMs = new Date(irr.scheduled_at).getTime();
    const hoursDiff = (schedMs - now) / 3600000;
    const when = new Date(irr.scheduled_at).toLocaleString([], {
      dateStyle: "medium",
      timeStyle: "short",
    });
    if (hoursDiff < 0) {
      drafts.push({
        title: `Overdue irrigation (${irr.method})`,
        body: `Scheduled ${irr.method} irrigation (${irr.water_litres ?? 0} L) for ${when} is overdue.`,
        severity: "critical",
      });
    } else if (hoursDiff <= 24) {
      drafts.push({
        title: `Upcoming irrigation due soon`,
        body: `${irr.method} irrigation (${irr.water_litres ?? 0} L) is scheduled for ${when}.`,
        severity: "info",
      });
    }
  }

  // 3. Tasks: due soon or overdue (for todo / in_progress)
  for (const task of tasks) {
    if (task.status === "done" || !task.due_date) continue;
    const days = daysBetween(task.due_date);
    if (days < 0) {
      drafts.push({
        title: `Overdue task: ${task.title}`,
        body: `Task "${task.title}" was due ${Math.abs(days)} day(s) ago (${task.due_date.slice(0, 10)}).`,
        severity: "critical",
      });
    } else if (days <= 2) {
      drafts.push({
        title: `Task due soon: ${task.title}`,
        body: `Task "${task.title}" is due ${days === 0 ? "today" : `in ${days} day(s)`} (${task.due_date.slice(0, 10)}).`,
        severity: "warning",
      });
    }
  }

  // 4. Equipment: service date near/overdue or broken
  for (const eq of equipment) {
    if (eq.status === "broken") {
      drafts.push({
        title: `Equipment broken: ${eq.name}`,
        body: `${eq.name} (${eq.type}) is marked as broken and needs attention.`,
        severity: "critical",
      });
    }
    if (eq.next_service) {
      const days = daysBetween(eq.next_service);
      if (days < 0) {
        drafts.push({
          title: `Service overdue: ${eq.name}`,
          body: `${eq.name} service was due ${Math.abs(days)} day(s) ago (${eq.next_service.slice(0, 10)}).`,
          severity: "critical",
        });
      } else if (days <= 14) {
        drafts.push({
          title: `Service due soon: ${eq.name}`,
          body: `${eq.name} is due for service in ${days} day(s) (${eq.next_service.slice(0, 10)}).`,
          severity: "warning",
        });
      }
    }
  }

  // 5. Crops: harvest due soon or overdue
  for (const crop of crops) {
    if (crop.stage === "harvested" || !crop.expected_harvest) continue;
    const days = daysBetween(crop.expected_harvest);
    if (days < 0) {
      drafts.push({
        title: `Harvest overdue: ${crop.crop_name}`,
        body: `${crop.crop_name} expected harvest (${crop.expected_harvest.slice(0, 10)}) has passed.`,
        severity: "warning",
      });
    } else if (days <= 7) {
      drafts.push({
        title: `Harvest approaching: ${crop.crop_name}`,
        body: `${crop.crop_name} is expected to be ready for harvest in ${days} day(s).`,
        severity: "info",
      });
    }
  }

  // 6. Weather: extreme conditions for first farm with coordinates
  const geoFarm = farms.find((f) => f.latitude && f.longitude);
  if (geoFarm) {
    try {
      const u = `https://api.open-meteo.com/v1/forecast?latitude=${geoFarm.latitude}&longitude=${geoFarm.longitude}&daily=temperature_2m_max,precipitation_sum,wind_speed_10m_max&forecast_days=3&timezone=auto`;
      const res = await fetch(u);
      if (res.ok) {
        const forecast = (await res.json()) as {
          daily?: {
            time: string[];
            temperature_2m_max: number[];
            precipitation_sum: number[];
            wind_speed_10m_max: number[];
          };
        };
        if (forecast.daily?.time) {
          for (let i = 0; i < forecast.daily.time.length; i++) {
            const d = forecast.daily.time[i];
            const hi = forecast.daily.temperature_2m_max[i] ?? 0;
            const rain = forecast.daily.precipitation_sum[i] ?? 0;
            const wind = forecast.daily.wind_speed_10m_max[i] ?? 0;
            if (hi > 40 || rain > 20 || wind > 40) {
              const reasons: string[] = [];
              if (hi > 40) reasons.push(`extreme heat (${Math.round(hi)}°C)`);
              if (rain > 20) reasons.push(`heavy rain (${Math.round(rain)} mm)`);
              if (wind > 40) reasons.push(`strong winds (${Math.round(wind)} km/h)`);
              drafts.push({
                title: `Extreme weather alert (${d})`,
                body: `${geoFarm.name}: ${reasons.join(", ")} forecast on ${d}. Consider postponing spraying and irrigation.`,
                severity: "critical",
              });
            }
          }
        }
      }
    } catch {
      // Ignore network errors during background weather check
    }
  }

  let created = 0;
  for (const d of drafts) {
    const key = `${d.title}::${d.body}`;
    if (existingKeys.has(key)) continue;
    existingKeys.add(key);
    try {
      await insertRow("notifications", {
        title: d.title,
        body: d.body,
        severity: d.severity,
        is_read: false,
      });
      created++;
    } catch {
      // Ignore individual insert errors
    }
  }

  return created;
}
