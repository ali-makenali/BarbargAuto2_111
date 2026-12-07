package ir.barbarg.auto.data

/**
 * Resolves sender/receiver contact fields from the live request, the dedicated
 * contact record, and the legacy route snapshot. It deliberately keeps the two
 * parties isolated so receiver data can never be used to fill sender fields.
 */
data class PartyContact(
    val firstName: String,
    val lastName: String,
    val mobile: String
) {
    val isComplete: Boolean
        get() = firstName.isNotBlank() && lastName.isNotBlank() && mobile.isNotBlank()
}

object PartyContactResolver {
    fun resolve(
        isSender: Boolean,
        request: Map<String, String>,
        savedParty: Map<String, String>,
        legacyRoute: Map<String, String>
    ): PartyContact {
        val sources = listOf(request, savedParty, legacyRoute)

        val nameKeys = if (isSender) {
            listOf("SenderName", "senderName", "sender_name", "senderFirstName", "sender_first_name", "s_name")
        } else {
            listOf("RecieverName", "ReceiverName", "receiverName", "receiver_name", "receiverFirstName", "receiver_first_name", "r_name")
        }
        val lastNameKeys = if (isSender) {
            listOf("SenderLastName", "senderLastName", "sender_last_name", "senderFamily", "sender_family", "s_family")
        } else {
            listOf("RecieverLastName", "ReceiverLastName", "receiverLastName", "receiver_last_name", "receiverFamily", "receiver_family", "r_family")
        }
        val mobileKeys = if (isSender) {
            listOf("SenderMobile", "senderMobile", "sender_mobile", "senderPhone", "sender_phone", "s_phone")
        } else {
            listOf("RecieverMobile", "ReceiverMobile", "receiverMobile", "receiver_mobile", "receiverPhone", "receiver_phone", "r_phone")
        }

        return PartyContact(
            firstName = firstNonBlank(sources, nameKeys),
            lastName = firstNonBlank(sources, lastNameKeys),
            mobile = firstNonBlank(sources, mobileKeys)
        )
    }

    private fun firstNonBlank(
        sources: List<Map<String, String>>,
        keys: List<String>
    ): String {
        for (source in sources) {
            for (key in keys) {
                val value = source[key]?.trim().orEmpty()
                if (value.isNotBlank() && value != "null" && value != "undefined") {
                    return value
                }
            }
        }
        return ""
    }
}
