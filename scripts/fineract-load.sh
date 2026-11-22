#!/usr/bin/env bash
# Q3 load test (docs/accounting-design.md 8.1): N payment-style batches (deposit + fee add + fee pay) on ONE
# savings account in the LOCAL Fineract (compose profile fineract). Prints the average batch time per block, so a
# slowdown as the account grows is visible. Usage: scripts/fineract-load.sh [N=3000] [BLOCK=250]. It leaves a
# "Load test" client and account behind; wipe local Fineract afterwards (docs/fineract.md).
set -u
N=${1:-3000}
BLOCK=${2:-250}
B=http://localhost:8090/fineract-provider/api/v1
F=(curl -s -u mifos:password -H "Fineract-Platform-TenantId: default" -H "Content-Type: application/json")
D='"dateFormat":"dd MMMM yyyy","locale":"en"'
T=$(date +"%d %B %Y")
RUN=$(date +%s)

prod=$("${F[@]}" "$B/savingsproducts" | grep -oE '"id":[0-9]+,"name":"Merchant settlement"' | grep -oE '[0-9]+' | head -1)
fee=$("${F[@]}" "$B/charges" | grep -oE '"id":[0-9]+,"name":"Collection fee"' | grep -oE '[0-9]+' | head -1)
mtn=$("${F[@]}" "$B/paymenttypes" | grep -oE '"id":[0-9]+,"name":"MTN collection"' | grep -oE '[0-9]+' | head -1)
cid=$("${F[@]}" -X POST "$B/clients" -d "{\"officeId\":1,\"legalFormId\":2,\"fullname\":\"Load test $RUN\",\"externalId\":\"load-$RUN\",\"active\":true,\"activationDate\":\"$T\",$D}" | grep -oE '"clientId":[0-9]+' | cut -d: -f2)
sid=$("${F[@]}" -X POST "$B/savingsaccounts" -d "{\"clientId\":$cid,\"productId\":$prod,\"externalId\":\"settle-load-$RUN\",\"submittedOnDate\":\"$T\",$D}" | grep -oE '"savingsId":[0-9]+' | cut -d: -f2)
"${F[@]}" -X POST "$B/savingsaccounts/$sid?command=approve" -d "{\"approvedOnDate\":\"$T\",$D}" >/dev/null
"${F[@]}" -X POST "$B/savingsaccounts/$sid?command=activate" -d "{\"activatedOnDate\":\"$T\",$D}" >/dev/null
echo "account $sid (product $prod, fee charge $fee, payment type $mtn)"

DQ=$(echo "$D" | sed 's/"/\\"/g')
errors=0
start_block=$(date +%s%N)
for i in $(seq 1 "$N"); do
  k="load-$RUN-$i"
  body="[{\"requestId\":1,\"relativeUrl\":\"savingsaccounts/$sid/transactions?command=deposit\",\"method\":\"POST\",\"headers\":[{\"name\":\"Content-Type\",\"value\":\"application/json\"},{\"name\":\"Idempotency-Key\",\"value\":\"$k:d\"}],\"body\":\"{\\\"transactionDate\\\":\\\"$T\\\",\\\"transactionAmount\\\":10000,\\\"paymentTypeId\\\":$mtn,\\\"externalId\\\":\\\"$k\\\",$DQ}\"},
{\"requestId\":2,\"relativeUrl\":\"savingsaccounts/$sid/charges\",\"method\":\"POST\",\"headers\":[{\"name\":\"Content-Type\",\"value\":\"application/json\"},{\"name\":\"Idempotency-Key\",\"value\":\"$k:fa\"}],\"body\":\"{\\\"chargeId\\\":$fee,\\\"amount\\\":300,\\\"dueDate\\\":\\\"$T\\\",$DQ}\"},
{\"requestId\":3,\"reference\":2,\"relativeUrl\":\"savingsaccounts/$sid/charges/\$.resourceId?command=paycharge\",\"method\":\"POST\",\"headers\":[{\"name\":\"Content-Type\",\"value\":\"application/json\"},{\"name\":\"Idempotency-Key\",\"value\":\"$k:fp\"}],\"body\":\"{\\\"amount\\\":300,\\\"dueDate\\\":\\\"$T\\\",$DQ}\"}]"
  out=$("${F[@]}" -X POST "$B/batches?enclosingTransaction=true" --data-binary "$body")
  if ! echo "$out" | grep -q '"requestId":3,"statusCode":200'; then errors=$((errors+1)); [ $errors -le 3 ] && echo "error at $i: ${out:0:300}"; fi
  if [ $((i % BLOCK)) -eq 0 ]; then
    now=$(date +%s%N)
    echo "batches $((i-BLOCK+1))-$i: avg $(( (now-start_block)/BLOCK/1000000 )) ms/batch, errors so far $errors"
    start_block=$now
  fi
done
echo "balance: $("${F[@]}" "$B/savingsaccounts/$sid" | grep -oE '"accountBalance":[0-9.]+') (expected $((N*9700)))"
# A read the gateway does: the account summary.
s=$(date +%s%N); "${F[@]}" "$B/savingsaccounts/$sid" >/dev/null; echo "GET account: $(( ($(date +%s%N)-s)/1000000 )) ms"
s=$(date +%s%N); "${F[@]}" "$B/savingsaccounts/$sid/transactions/external-id/load-$RUN-1" >/dev/null; echo "GET transaction by externalId: $(( ($(date +%s%N)-s)/1000000 )) ms"
