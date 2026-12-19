import { Component, inject } from '@angular/core';
import { CommonModule } from '@angular/common';
import { FormsModule } from '@angular/forms';
import { IonicModule, NavController, AlertController } from '@ionic/angular';
import { ApiService } from '../../services/api.service';
import { AlertService } from '../../services/alert.service';

@Component({
  standalone: true,
  selector: 'app-deleted-invoices',
  imports: [CommonModule, FormsModule, IonicModule],
  templateUrl: './deleted-invoices.page.html',
  styleUrls: ['./deleted-invoices.page.scss']
})
export class DeletedInvoicesPage {
  private api = inject(ApiService);
  private nav = inject(NavController);
  private alerts = inject(AlertController);
  private alertService = inject(AlertService);

  invoices: any[] = [];
  filteredInvoices: any[] = [];
  loading = false;
  clearing = false;
  restoringId: number | null = null;
  error = '';

  // Search state (copied from Invoice Report Page)
  searchTerm = '';
  selectedSearchKeyword = '';
  showSearchSuggestions = false;
  searchSuggestions: any[] = [];

  ionViewWillEnter(): void { this.load(); }
  goBack(): void { this.nav.navigateRoot('pages/invoices'); }

  load(): void {
    if (this.loading) return;
    this.loading = true;
    this.error = '';
    this.api.getDeletedInvoices().subscribe({
      next: rows => {
        this.invoices = rows || [];
        this.filterInvoices();
        this.loading = false;
      },
      error: err => {
        this.error = err?.error?.message || 'Unable to load deleted invoices. Update the Live API and try again.';
        this.loading = false;
      }
    });
  }

  getInvoiceCustomerName(inv: any): string {
    return (inv?.customerName || inv?.CustomerName || ('Customer #' + (inv?.customerId ?? inv?.CustomerId ?? ''))).toString();
  }

  getCustomerCode(inv: any): string {
    return (inv?.customerCode || inv?.CustomerCode || '').toString();
  }

  getDocNo(inv: any): string {
    return (inv?.docNo || inv?.invoiceNumber || ('Invoice #' + (inv?.id ?? ''))).toString();
  }

  onInvoiceSearchInput(): void {
    const term = (this.searchTerm || '').trim();
    if (!term) {
      this.searchSuggestions = [];
      this.showSearchSuggestions = false;
      this.selectedSearchKeyword = '';
      this.filterInvoices();
      return;
    }

    if (this.selectedSearchKeyword && this.selectedSearchKeyword.toLowerCase() !== term.toLowerCase()) {
      this.selectedSearchKeyword = '';
    }

    this.searchSuggestions = this.buildKeywordSuggestions(term, this.invoices || []);
    this.showSearchSuggestions = this.searchSuggestions.length > 0;
    this.filterInvoices();
  }

  buildKeywordSuggestions(term: string, list: any[]): any[] {
    const cleanTerm = term.toLowerCase();
    const customerMap = new Map<string, { count: number; code: string; name: string }>();
    const docList: { docNo: string; custName: string; total: number }[] = [];

    for (const inv of list) {
      const custName = this.getInvoiceCustomerName(inv).trim();
      const custCode = this.getCustomerCode(inv).trim();
      const docNo = this.getDocNo(inv).trim();

      const matchesCust = custName.toLowerCase().includes(cleanTerm) || custCode.toLowerCase().includes(cleanTerm);
      if (matchesCust) {
        const key = custName || custCode;
        if (key) {
          const entry = customerMap.get(key) || { count: 0, code: custCode, name: custName };
          entry.count++;
          customerMap.set(key, entry);
        }
      }

      if (docNo.toLowerCase().includes(cleanTerm)) {
        docList.push({
          docNo,
          custName,
          total: inv.totalAmount || inv.amount || 0
        });
      }
    }

    const suggestions: any[] = [];
    customerMap.forEach(val => {
      suggestions.push({
        type: 'customer',
        keyword: val.name,
        displayTitle: val.name,
        subtitle: val.code ? `${val.code} • ${val.count} invoice${val.count > 1 ? 's' : ''}` : `${val.count} invoice${val.count > 1 ? 's' : ''}`,
        count: val.count
      });
    });

    suggestions.sort((a, b) => b.count - a.count);

    docList.slice(0, 5).forEach(d => {
      suggestions.push({
        type: 'docNo',
        keyword: d.docNo,
        displayTitle: `# ${d.docNo}`,
        subtitle: d.custName ? `${d.custName} • RM ${Number(d.total).toFixed(2)}` : `RM ${Number(d.total).toFixed(2)}`,
        count: 1
      });
    });

    return suggestions;
  }

  selectKeywordSuggestion(suggestion: any): void {
    this.selectedSearchKeyword = suggestion.keyword;
    this.searchTerm = suggestion.keyword;
    this.showSearchSuggestions = false;
    this.filterInvoices();
  }

  viewAllSearchMatches(): void {
    this.selectedSearchKeyword = this.searchTerm;
    this.showSearchSuggestions = false;
    this.filterInvoices();
  }

  clearSelectedKeyword(): void {
    this.selectedSearchKeyword = '';
    this.searchTerm = '';
    this.showSearchSuggestions = false;
    this.searchSuggestions = [];
    this.filterInvoices();
  }

  clearInvoiceSearch(): void {
    this.clearSelectedKeyword();
  }

  filterInvoices(): void {
    const term = (this.selectedSearchKeyword || this.searchTerm || '').toLowerCase().trim();
    this.filteredInvoices = this.invoices.filter(inv => {
      const custName = this.getInvoiceCustomerName(inv).toLowerCase();
      const custCode = this.getCustomerCode(inv).toLowerCase();
      const invNum = (inv.invoiceNumber || '').toLowerCase();
      const docNo = this.getDocNo(inv).toLowerCase();
      const rawCustName = (inv.customerName || inv.CustomerName || '').toLowerCase();
      const custIdStr = String(inv.customerId ?? inv.CustomerId ?? '');

      return !term ||
        invNum.includes(term) ||
        docNo.includes(term) ||
        custName.includes(term) ||
        custCode.includes(term) ||
        rawCustName.includes(term) ||
        (term === custIdStr) ||
        ('customer #' + custIdStr).includes(term);
    });
  }

  async clearHistory(): Promise<void> {
    if (this.clearing || this.invoices.length === 0) return;

    const confirmed = await this.alertService.confirm(
      'Clear all history?',
      `Permanently delete all ${this.invoices.length} deleted invoice(s)? This cannot be undone.`,
      'Yes, clear all!',
      'Cancel'
    );
    if (!confirmed) return;

    this.clearing = true;
    this.error = '';
    this.api.clearDeletedInvoices().subscribe({
      next: () => {
        this.clearing = false;
        this.invoices = [];
        this.filteredInvoices = [];
        this.clearSelectedKeyword();
        this.alertService.toast('Deleted invoice history cleared!', 'success');
      },
      error: err => {
        const msg = err?.error?.message || 'Unable to clear deleted invoices history. Make sure the Live API is updated.';
        this.error = msg;
        this.alertService.toast(msg, 'error');
        this.clearing = false;
      }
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
