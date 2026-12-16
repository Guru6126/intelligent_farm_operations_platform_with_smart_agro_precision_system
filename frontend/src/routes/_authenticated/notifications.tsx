import { createFileRoute } from "@tanstack/react-router";
import { useMutation, useQuery, useQueryClient } from "@tanstack/react-query";
import { Bell, CheckCheck, Trash2, AlertTriangle, Info, OctagonAlert } from "lucide-react";
import { toast } from "sonner";
import { PageHeader } from "@/components/AppShell";
import { Button } from "@/components/ui/button";
import { deleteRow, listRows, updateRow } from "@/services/crud";
import { api } from "@/lib/api";
import type { Notification } from "@/lib/types";

export const Route = createFileRoute("/_authenticated/notifications")({
  head: () => ({ meta: [{ title: "Notifications — AgroPrecision" }, { name: "description", content: "Alerts for stock, tasks and farm events." }] }),
  component: NotificationsPage,
});

function NotificationsPage() {
  const qc = useQueryClient();
  const { data: rawData = [], isLoading } = useQuery({ queryKey: ["notifications"], queryFn: () => listRows<Notification>("notifications", { orderBy: "created_at" }) });
  const data = rawData.filter((n, idx, arr) => {
    const key = `${n.title}::${n.body ?? ""}`;
    return arr.findIndex((x) => `${x.title}::${x.body ?? ""}` === key) === idx;
  });
  const markAll = useMutation({
    mutationFn: () => api("/api/notifications/read-all", { method: "POST" }),
    onSuccess: () => qc.invalidateQueries(), onError: (e: Error) => toast.error(e.message),
  });
  const markOne = useMutation({
    mutationFn: (id: string) => updateRow("notifications", id, { is_read: true }),
    onSuccess: () => qc.invalidateQueries(),
  });
  const del = useMutation({ mutationFn: (id: string) => deleteRow("notifications", id), onSuccess: () => qc.invalidateQueries() });

  return (
    <div className="space-y-6">
      <PageHeader icon={Bell} title="Notifications" subtitle="Generated automatically from stock levels, task assignments and more.">
        <Button variant="lime" onClick={() => markAll.mutate()} loading={markAll.isPending} disabled={!data.some((n) => !n.is_read)}><CheckCheck /> Mark all read</Button>
      </PageHeader>
      {isLoading && <p className="text-sm text-muted-foreground">Loading…</p>}
      {!isLoading && !data.length && <p className="rounded-2xl border bg-card p-10 text-center text-muted-foreground">You're all caught up.</p>}
      <ul className="space-y-3">
        {data.map((n, i) => {
          const Icon = n.severity === "critical" ? OctagonAlert : n.severity === "warning" ? AlertTriangle : Info;
          return (
            <li key={n.id}
              className={`animate-slide-in flex items-start gap-4 rounded-2xl border bg-card p-4 shadow-soft transition ${n.is_read ? "opacity-65 text-muted-foreground" : "border-l-4 border-l-primary text-black"}`}
              style={{ animationDelay: `${Math.min(i, 10) * 40}ms` }}>
              <Icon className={`mt-0.5 size-5 shrink-0 ${n.is_read ? "text-muted-foreground" : n.severity === "critical" ? "text-destructive" : n.severity === "warning" ? "text-sun" : "text-primary"}`} />
              <div className="flex-1">
                <div className="flex flex-wrap items-center gap-2">
                  <span className={n.is_read ? "font-medium text-muted-foreground" : "font-semibold text-black"}>{n.title}</span>
                  <span className="rounded-full bg-muted px-2 text-[10px] uppercase text-muted-foreground">{n.severity}</span>
                  {!n.is_read && <span className="text-xs font-semibold text-primary">Active</span>}
                </div>
                {n.body && <p className={`mt-0.5 text-sm ${n.is_read ? "text-muted-foreground" : "text-black/80"}`}>{n.body}</p>}
              </div>
              <div className="flex shrink-0 items-center gap-2">
                {!n.is_read && (
                  <Button
                    size="sm"
                    variant="outline"
                    className="h-8 text-xs"
                    disabled={markOne.isPending}
                    onClick={() => markOne.mutate(n.id)}
                  >
                    Mark as read
                  </Button>
                )}
                <Button
                  size="sm"
                  variant="ghost"
                  aria-label="Remove notification"
                  className="h-8 px-2 text-muted-foreground hover:bg-destructive-soft hover:text-destructive"
                  disabled={del.isPending}
                  onClick={() => del.mutate(n.id)}
                >
                  <Trash2 className="size-4" />
                  <span className="ml-1 text-xs">Remove</span>
                </Button>
              </div>
            </li>
          );
        })}
      </ul>
    </div>
  );
}
