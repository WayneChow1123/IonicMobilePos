/** Strict association checks for credit notes carried in offline invoice caches. */
export function creditNoteBelongsToInvoice(cn: any, invoice: any): boolean {
  if (!cn || !invoice) return false;

  const targetId = cn.invoiceId ?? cn.InvoiceId;
  const targetNumber = String(cn.invoiceNumber ?? cn.InvoiceNumber ?? '').trim().toLowerCase();
  const invoiceIds = [invoice.id, invoice.Id, invoice.serverId, invoice.offlineReferenceId, invoice.clientId]
    .filter(value => value !== undefined && value !== null && String(value).trim() !== '')
    .map(value => String(value));
  const invoiceNumbers = [invoice.invoiceNumber, invoice.InvoiceNumber, invoice.docNo]
    .filter(value => value !== undefined && value !== null && String(value).trim() !== '')
    .map(value => String(value).trim().toLowerCase());

  const idMatches = targetId !== undefined && targetId !== null && String(targetId) !== '0' && invoiceIds.includes(String(targetId));
  const numberMatches = !!targetNumber && invoiceNumbers.includes(targetNumber);
  const hasTarget = (targetId !== undefined && targetId !== null && String(targetId) !== '' && String(targetId) !== '0') || !!targetNumber;
  if (!hasTarget || (!idMatches && !numberMatches)) return false;

  const cnCustomerId = cn.customerId ?? cn.CustomerId ?? cn.customer?.id;
  const invoiceCustomerId = invoice.customerId ?? invoice.CustomerId ?? invoice.customer?.id;
  if (cnCustomerId != null && invoiceCustomerId != null && String(cnCustomerId) !== String(invoiceCustomerId)) return false;
  return true;
}

export function sanitizeInvoiceCreditNotes(invoice: any): void {
  if (!invoice) return;
  const notes = invoice.creditNotes ?? invoice.CreditNotes;
  if (!Array.isArray(notes)) return;
  const valid = notes.filter((cn: any) => creditNoteBelongsToInvoice(cn, invoice));
  if (valid.length === notes.length) return;
  invoice.creditNotes = valid;
  if (invoice.CreditNotes !== undefined) invoice.CreditNotes = valid;
  const cnTotal = valid
    .filter((cn: any) => !(String(cn.cnNumber ?? cn.CNNumber ?? '').startsWith('CN-CHG')))
    .reduce((sum: number, cn: any) => sum + (Number(cn.amount ?? cn.Amount) || 0), 0);
  invoice.cnTotal = cnTotal;
  invoice.CNTotal = cnTotal;
  invoice.hasCreditNote = cnTotal > 0.01;
  invoice.HasCreditNote = invoice.hasCreditNote;
  invoice.balance = Math.max(0,
    Number(invoice.totalAmount ?? invoice.TotalAmount ?? 0)
    - Number(invoice.paidAmount ?? invoice.PaidAmount ?? 0)
    - Number(invoice.creditUsed ?? invoice.CreditUsed ?? 0)
    - cnTotal
  );
}

/** Hide locally deleted CNs while their DELETE_CN operation is still pending sync. */
export function removeQueuedDeletedCreditNotes(invoice: any, queue: any[]): void {
  if (!invoice || !Array.isArray(queue)) return;
  const deletes = queue.filter(task => task.type === 'DELETE_CN');
  if (!deletes.length) return;
  const notes = invoice.creditNotes ?? invoice.CreditNotes;
  if (!Array.isArray(notes)) return;
  const deletedIds = new Set(deletes.map(task => String(task.payload?.cnId ?? '')));
  const deletedNumbers = new Set(deletes.map(task => String(task.payload?.cnNumber ?? '')));
  const filtered = notes.filter((cn: any) =>
    !deletedIds.has(String(cn.id ?? cn.Id ?? '')) &&
    !deletedNumbers.has(String(cn.cnNumber ?? cn.CNNumber ?? ''))
  );
  if (filtered.length === notes.length) return;
  invoice.creditNotes = filtered;
  if (invoice.CreditNotes !== undefined) invoice.CreditNotes = filtered;
  const cnTotal = filtered
    .filter((cn: any) => !String(cn.cnNumber ?? cn.CNNumber ?? '').startsWith('CN-CHG'))
    .reduce((sum: number, cn: any) => sum + (Number(cn.amount ?? cn.Amount) || 0), 0);
  invoice.cnTotal = invoice.CNTotal = cnTotal;
  invoice.hasCreditNote = invoice.HasCreditNote = cnTotal > 0.01;
  invoice.balance = Math.max(0,
    Number(invoice.totalAmount ?? invoice.TotalAmount ?? 0)
    - Number(invoice.paidAmount ?? invoice.PaidAmount ?? 0)
    - Number(invoice.creditUsed ?? invoice.CreditUsed ?? 0)
    - cnTotal);
}
