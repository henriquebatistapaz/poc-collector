#!/bin/zsh
# Cria (ou troca) a chave da API interna. A chave fica só no Chaveiro do Mac; o servidor recebe a
# impressão digital com validade e escopo. Uso: zsh scripts/criar-chave-api.sh [leitura|total] [dias]
set -euo pipefail
servico="poc-collector-api"
escopo="${1:-leitura}"
dias="${2:-90}"
if [[ "$escopo" != (leitura|total) || "$dias" != <1-365> ]]; then
  print -u2 "Uso: zsh scripts/criar-chave-api.sh [leitura|total] [dias, de 1 a 365]"
  exit 1
fi
chave="$(openssl rand -hex 32)"
validade="$(date -u -v+"${dias}"d +%F)"
impressao="$(print -rn -- "$chave" | shasum -a 256 | cut -d' ' -f1)"
# Pela entrada padrão: argumento de comando aparece na lista de processos.
print -r -- "add-generic-password -U -a API -s $servico -w $chave" | security -i
if [[ "$(security find-generic-password -s "$servico" -w)" != "$chave" ]]; then
  print -u2 "Não consegui guardar a chave no Chaveiro. A anterior continua valendo."
  exit 1
fi
print "Chave criada ($escopo, vale até $validade). Suba o servidor com:"
print "export INTERNAL_API_CREDENTIAL='$impressao:$validade:$escopo'"
print "Para copiar a chave: security find-generic-password -s $servico -w | pbcopy"
