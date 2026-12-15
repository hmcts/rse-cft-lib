// Client-side validation of the card form, as GOV.UK Pay's hosted page does before it submits.
(function () {
  var form = document.getElementById('card-details');
  var value = function (id) { return document.getElementById(id).value.trim(); };
  var luhn = function (digits) {
    var sum = 0;
    for (var i = 0; i < digits.length; i++) {
      var d = Number(digits[digits.length - 1 - i]);
      if (i % 2 === 1) { d *= 2; if (d > 9) { d -= 9; } }
      sum += d;
    }
    return sum % 10 === 0;
  };
  var isAmex = function (digits) { return /^3[47]/.test(digits); };
  var cardNumber = document.getElementById('card-no');
  cardNumber.addEventListener('input', function () {
    var amex = isAmex(cardNumber.value.replace(/\D/g, ''));
    document.getElementById('cvc-hint').textContent = amex
      ? 'The last 4 digits after the card number on the front'
      : 'The last 3 digits on the back of the card';
  });
  var check = function () {
    var errors = [];
    var digits = value('card-no').replace(/[\s-]/g, '');
    if (!/^\d+$/.test(digits) || !luhn(digits)) {
      errors.push(['card-no', 'Enter a valid card number']);
    } else if (digits.length < 12 || digits.length > 19) {
      errors.push(['card-no', 'Card number is not the correct length']);
    }
    var month = Number(value('expiry-month'));
    var yearText = value('expiry-year');
    var year = yearText.length === 2 ? 2000 + Number(yearText) : Number(yearText);
    if (!/^\d{1,2}$/.test(value('expiry-month')) || month < 1 || month > 12 || !/^(\d{2}|\d{4})$/.test(yearText)) {
      errors.push(['expiry-month', 'Enter a valid expiry date']);
    } else {
      var now = new Date();
      if (year < now.getFullYear() || (year === now.getFullYear() && month < now.getMonth() + 1)) {
        errors.push(['expiry-month', 'Enter an expiry date in the future']);
      }
    }
    if (!value('cardholder-name')) {
      errors.push(['cardholder-name', 'Enter the name as it appears on the card']);
    }
    var cvc = value('cvc');
    if (!(isAmex(digits) ? /^\d{4}$/ : /^\d{3}$/).test(cvc)) {
      errors.push(['cvc', 'Enter a valid card security code']);
    }
    if (!value('address-line-1')) {
      errors.push(['address-line-1', 'Enter address line 1, typically the building and street']);
    }
    if (!value('address-city')) {
      errors.push(['address-city', 'Enter a valid town/city']);
    }
    var postcode = value('address-postcode');
    var uk = document.getElementById('address-country').value === 'United Kingdom';
    if (!postcode || (uk && !/^[A-Za-z]{1,2}\d[A-Za-z\d]?\s*\d[A-Za-z]{2}$/.test(postcode))) {
      errors.push(['address-postcode', 'Enter a valid postcode']);
    }
    if (!/^[^\s@]+@[^\s@]+\.[^\s@]+$/.test(value('email'))) {
      errors.push(['email', 'Enter a valid email']);
    }
    return { errors: errors, digits: digits };
  };
  form.addEventListener('submit', function (event) {
    var result = check();
    document.querySelectorAll('[data-field]').forEach(function (group) {
      group.classList.remove('govuk-form-group--error');
      group.querySelector('.govuk-error-message').setAttribute('hidden', '');
    });
    var list = document.getElementById('error-list');
    list.innerHTML = '';
    if (result.errors.length === 0) {
      cardNumber.value = result.digits;
      return;
    }
    event.preventDefault();
    result.errors.forEach(function (error) {
      var group = document.querySelector('[data-field="' + error[0] + '"]');
      group.classList.add('govuk-form-group--error');
      var message = document.getElementById('error-' + error[0]);
      message.querySelector('.msg').textContent = error[1];
      message.removeAttribute('hidden');
      var item = document.createElement('li');
      var link = document.createElement('a');
      link.href = '#' + error[0];
      link.textContent = error[1];
      item.appendChild(link);
      list.appendChild(item);
    });
    var summary = document.getElementById('error-summary');
    summary.removeAttribute('hidden');
    summary.focus();
  });
})();
