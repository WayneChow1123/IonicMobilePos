import { Component, inject } from '@angular/core';
import { CommonModule } from '@angular/common';
import { IonicModule, NavController } from '@ionic/angular';
import { ApiService } from '../../services/api.service';

@Component({
  standalone: true,
  selector: 'app-audit-log',
  imports: [CommonModule, IonicModule],
  templateUrl: './audit-log.page.html',
  styleUrls: ['./audit-log.page.scss']
})
export class AuditLogPage {
  private api = inject(ApiService);
  private nav = inject(NavController);
  rows: any[] = [];
  loading = false;
  error = '';
  private beforeId?: number;

  ionViewWillEnter(): void { void this.load(true); }
  goBack(): void { this.nav.navigateRoot('pages/setting'); }

  async load(reset = false): Promise<void> {
    if (this.loading) return;
    this.loading = true;
    this.error = '';
    if (reset) { this.rows = []; this.beforeId = undefined; }
    this.api.getAuditLogs(this.beforeId).subscribe({
      next: data => {
        this.rows = reset ? data : [...this.rows, ...data];
        this.beforeId = data.length ? Number(data[data.length - 1].id) : this.beforeId;
        this.loading = false;
      },
      error: err => {
        this.error = err?.error?.message || 'Cannot load Audit Log. Confirm the updated API is deployed and the server is reachable.';
        this.loading = false;
      }
    });
  }
}
