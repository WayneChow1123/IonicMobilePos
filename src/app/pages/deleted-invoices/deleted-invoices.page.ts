import { Component, inject } from '@angular/core';
import { CommonModule } from '@angular/common';
import { IonicModule, NavController, AlertController } from '@ionic/angular';
import { ApiService } from '../../services/api.service';

@Component({
  standalone: true,
  selector: 'app-deleted-invoices',
  imports: [CommonModule, IonicModule],
  templateUrl: './deleted-invoices.page.html',
  styleUrls: ['./deleted-invoices.page.scss']
})
export class DeletedInvoicesPage {
  private api = inject(ApiService);
  private nav = inject(NavController);
  private alerts = inject(AlertController);
  invoices: any[] = [];
  loading = false;
  restoringId: number | null = null;
  error = '';

  ionViewWillEnter(): void { this.load(); }
  goBack(): void { this.nav.navigateRoot('pages/invoices'); }

  load(): void {
    if (this.loading) return;
    this.loading = true;
    this.error = '';
    this.api.getDeletedInvoices().subscribe({
      next: rows => { this.invoices = rows || []; this.loading = false; },
      error: err => { this.error = err?.error?.message || 'Unable to load deleted invoices. Update the Live API and try again.'; this.loading = false; }
    });
  }

  async restore(invoice: any): Promise<void> {
    const alert = await this.alerts.create({
      header: 'Restore invoice?',
      message: `Restore ${invoice.invoiceNumber || ('Invoice #' + invoice.id)}? Its stock and account adjustments will be applied again.`,
      buttons: [
        { text: 'Cancel', role: 'cancel' },
        { text: 'Restore', role: 'confirm' }
      ]
    });
    await alert.present();
    const result = await alert.onDidDismiss();
    if (result.role !== 'confirm' || this.restoringId !== null) return;

    this.restoringId = Number(invoice.id);
    this.api.restoreInvoice(this.restoringId).subscribe({
      next: () => { this.restoringId = null; this.load(); },
      error: err => {
        this.error = err?.error?.message || 'Unable to restore this invoice.';
        this.restoringId = null;
      }
    });
  }
}
